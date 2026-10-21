package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import io.netty.channel.*;
import jakarta.annotation.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** 每个实例各自读取完整日志；这里只保存本机 socket 与读取进度，正文事实在 Redis/PG。 */
@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentRealtimeServiceImpl implements DocumentRealtimeService {
    private static final Logger log=LoggerFactory.getLogger(DocumentRealtimeServiceImpl.class);
    private final DocumentContentService content;
    private final DocumentUpdateSyncService sync;
    private final Executor workers;
    private final Executor writeWorkers;
    private final long pollMs;
    @Value("${app.document-log.write-max-pending-bytes:16777216}")
    private long maxPendingWriteBytes=16*1024*1024;
    @Value("${app.document-log.write-max-queue-wait-ms:500}")
    private long maxWriteQueueWaitMs=500;
    private final java.util.concurrent.atomic.AtomicLong pendingWriteBytes=new java.util.concurrent.atomic.AtomicLong();
    private DocumentMetrics metrics=DocumentMetrics.NOOP;
    @Value("${app.document-log.sync-max-batches-per-round:8}")
    private int maxBatchesPerRound=8;
    @Value("${app.document-log.sync-round-budget-ms:50}")
    private long roundBudgetMs=50;
    @Value("${app.document-log.progress-heartbeat-ms:1000}")
    private long progressHeartbeatMs=1000;
    private final ConcurrentHashMap<Long,Room> rooms=new ConcurrentHashMap<>();
    @Autowired
    public void bindMetrics(DocumentMetrics metrics) {
        this.metrics=metrics;
        metrics.gauge("ccw.document.write.pending.bytes", "Payload bytes reserved by queued AND executing writes", pendingWriteBytes::get);
        metrics.gauge("ccw.document.local.rooms", "Documents with content connections on this node", rooms::size);
        metrics.gauge("ccw.document.local.connections", "Content connections, not distinct users",
                () -> roomSum(r -> r.channels.size()));
        metrics.gauge("ccw.document.delivery.lag", "Sum of sampled head minus node delivery cursor; not browser APPLIED",
                () -> roomSum(r -> r.observedAt == 0 ? Double.NaN : Math.max(0, r.observedHead - r.cursor)));
        metrics.gauge("ccw.document.archive.lag", "Unarchived updates for locally active documents; duplicated across nodes",
                () -> roomSum(r -> r.observedAt == 0 ? Double.NaN : Math.max(0, r.observedHead - r.observedArchived)));
        metrics.gauge("ccw.document.watermark.age.seconds", "Oldest local room sample age; zero with no rooms",
                this::oldestSampleAge);
    }

    private double roomSum(java.util.function.ToDoubleFunction<Room> value) {
        double total = 0;
        for (Room room : rooms.values()) synchronized (room) { total += value.applyAsDouble(room); }
        return total;
    }
    private double oldestSampleAge() {
        double oldest = 0;
        long now = System.nanoTime();
        for (Room room : rooms.values()) synchronized (room) {
            oldest = Math.max(oldest, (now - (room.observedAt == 0 ? room.createdAt : room.observedAt)) / 1e9);
        }
        return oldest;
    }
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"document-pump"));
    private static class Room {
        final Map<ChannelId,Channel> channels=new HashMap<>();
        long cursor,rewind=Long.MAX_VALUE,nextAttempt;
        long observedHead, observedArchived, observedAt;
        long membershipVersion, progressVersion=-1, progressHead=-1, progressArchived=-1, progressAt;
        final long createdAt = System.nanoTime();
        int failures;
        boolean busy, wakePending;
        final String generation;
        Room(long cursor,String generation) { this.cursor=cursor; this.generation=generation; }
    }
    public DocumentRealtimeServiceImpl(DocumentContentService content,DocumentUpdateSyncService sync,
            @Qualifier("documentUpdateSyncWorkers") Executor workers,
            @Qualifier("documentUpdateWriteWorkers") Executor writeWorkers,
            @Value("${app.document-log.poll-interval-ms:100}") long pollMs) {
        if(pollMs<20) throw new IllegalArgumentException("Poll interval must be >=20ms");
        this.content=content; this.sync=sync; this.workers=workers; this.writeWorkers=writeWorkers; this.pollMs=pollMs;
    }
    public DocumentContentService content() { return content; }
    public <T> CompletableFuture<T> work(Supplier<T> action) {
        return write(0,action); // JOIN initialization shares the bounded task queue, without a client payload.
    }
    public <T> CompletableFuture<T> write(int payloadBytes,Supplier<T> action) {
        if(payloadBytes<0) return CompletableFuture.failedFuture(new IllegalArgumentException("Negative payload size"));
        long current;
        do {
            current=pendingWriteBytes.get();
            if(payloadBytes>maxPendingWriteBytes-current) {
                metrics.writeAdmissionRejected(DocumentMetrics.WriteRejection.BYTE_BUDGET);
                return CompletableFuture.failedFuture(overloaded("Pending document payload budget exhausted"));
            }
        } while(!pendingWriteBytes.compareAndSet(current,current+payloadBytes));
        long submitted=System.nanoTime();
        try {
            var execution=CompletableFuture.supplyAsync(()->{
                long started=System.nanoTime();
                metrics.writeQueueWait(started-submitted);
                try {
                    // Expired work must not reach Redis; already executing writes are never cancelled/re-ACKed.
                    if(started-submitted>TimeUnit.MILLISECONDS.toNanos(maxWriteQueueWaitMs)) {
                        metrics.writeAdmissionRejected(DocumentMetrics.WriteRejection.QUEUE_DEADLINE);
                        throw overloaded("Document write waited too long; retry with the same update identity");
                    }
                    return action.get();
                } finally { pendingWriteBytes.addAndGet(-payloadBytes); }
            },writeWorkers);
            // Caller cancellation must not skip the queued supplier and leak its byte reservation.
            return execution.copy();
        } catch(RuntimeException e) {
            pendingWriteBytes.addAndGet(-payloadBytes);
            return CompletableFuture.failedFuture(e instanceof RejectedExecutionException
                    ? overloaded("Document workers are temporarily busy") : e);
        }
    }
    private static RealtimeRequestException overloaded(String message) {
        return new RealtimeRequestException(RealtimeErrorCode.SERVER_OVERLOADED,message);
    }
    private <T> CompletableFuture<T> readWork(Supplier<T> action) {
        return submit(action, workers);
    }
    private <T> CompletableFuture<T> submit(Supplier<T> action, Executor executor) {
        try { return CompletableFuture.supplyAsync(action,executor); }
        catch(RejectedExecutionException e) {
            return CompletableFuture.failedFuture(new RealtimeRequestException(
                    RealtimeErrorCode.SERVER_OVERLOADED,"Document workers are temporarily busy"));
        }
        catch(RuntimeException e) { return CompletableFuture.failedFuture(e); }
    }
    @PostConstruct void start() {
        if(maxPendingWriteBytes<1024*1024 || maxPendingWriteBytes>64L*1024*1024 || maxWriteQueueWaitMs<25 || maxWriteQueueWaitMs>5000)
            throw new IllegalArgumentException("Write budget must be 1..64 MiB and queue wait 25..5000ms");
        if(maxBatchesPerRound<1 || maxBatchesPerRound>64 || roundBudgetMs<1 || roundBudgetMs>1000)
            throw new IllegalArgumentException("Sync batches must be 1..64 and round budget 1..1000ms");
        if(progressHeartbeatMs<100 || progressHeartbeatMs>5000)
            throw new IllegalArgumentException("Progress heartbeat must be 100..5000ms");
        timer.scheduleWithFixedDelay(this::tick,pollMs,pollMs,TimeUnit.MILLISECONDS);
    }
    @PreDestroy void stop() { timer.shutdownNow(); rooms.values().forEach(r->{synchronized(r){r.channels.values().forEach(Channel::close);}}); }
    public void register(long id,long snapshotSeq,String generation,Channel channel) {
        rooms.compute(id,(key,room)->{
            if(room!=null && !room.generation.equals(generation)) {
                for(Channel old:channels(room)) old.close();
                room=null;
            }
            if(room==null) room=new Room(snapshotSeq,generation);
            synchronized(room) {
                room.channels.put(channel.id(),channel);
                room.membershipVersion++;
                // 新连接需要从自己的快照追赶。已追上的连接按 lastSent 去重，不重复应用。
                if(room.busy) room.rewind=Math.min(room.rewind,snapshotSeq);
                else room.cursor=Math.min(room.cursor,snapshotSeq);
            }
            return room;
        });
    }
    public void unregister(long id,Channel channel) {
        rooms.computeIfPresent(id,(key,room)->{synchronized(room){room.channels.remove(channel.id());return room.channels.isEmpty()?null:room;}});
    }
    private void tick() {
        try { rooms.forEach(this::round); }
        catch(Exception e) { log.warn("Document scheduling failed",e); }
    }
    @org.springframework.context.event.EventListener
    public void onUpdateAvailable(DocumentUpdateAvailable hint) {
        Room room=rooms.get(hint.documentId());
        if(room==null) return;
        synchronized(room) {
            if(room.busy) { room.wakePending=true; return; }
        }
        round(hint.documentId(),room);
    }
    private void round(long id,Room room) {
        final long cursor;
        final long membershipVersion;
        synchronized(room) {
            if(room.busy || room.channels.isEmpty() || room.nextAttempt>System.nanoTime()) return;
            room.busy=true; cursor=room.cursor;
            membershipVersion=room.membershipVersion;
            room.wakePending=false;
        }
        readWork(()->{
            var marks=content.watermarks(id);
            if(!room.generation.equals(marks.getGeneration())) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed");
            return marks;
        })
            .thenCompose(watermarks->{
                synchronized (room) {
                    room.observedHead = watermarks.getHead(); room.observedArchived = watermarks.getArchived();
                    room.observedAt = System.nanoTime();
                }
                if(watermarks.getHead()<cursor) return CompletableFuture.<Long>failedFuture(
                    new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed; reconnect"));
                long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(roundBudgetMs);
                var delivery=watermarks.getHead()==cursor ? CompletableFuture.completedFuture(cursor)
                        : drain(id,cursor,watermarks.getHead(),maxBatchesPerRound,deadline);
                return delivery.thenApply(next->{
                    boolean notify;
                    synchronized(room) {
                        long now=System.nanoTime();
                        notify=room.progressVersion!=membershipVersion || room.progressHead!=watermarks.getHead()
                                || room.progressArchived!=watermarks.getArchived()
                                || now-room.progressAt>=TimeUnit.MILLISECONDS.toNanos(progressHeartbeatMs);
                        if(notify) {
                            // 只确认本轮开始前的成员版本；处理中新增的连接下一轮仍会收到进度。
                            room.progressVersion=membershipVersion;
                            room.progressHead=watermarks.getHead(); room.progressArchived=watermarks.getArchived();
                            room.progressAt=now;
                        }
                    }
                    if(notify) for(Channel channel:channels(room)) dispatch(channel,true,h->h.contentProgress(
                            channel.pipeline().context(h),watermarks.getHead(),watermarks.getArchived(),room.generation));
                    return next;
                });
            }).whenComplete((next,failure)->{
                boolean wakeAgain;
                synchronized(room) {
                    if(failure==null) { room.cursor=Math.min(next,room.rewind); room.failures=0; }
                    else {
                        room.cursor=Math.min(room.cursor,room.rewind);
                        room.failures++;
                        room.nextAttempt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.min(2000,100L<<Math.min(room.failures,4)));
                    }
                    room.rewind=Long.MAX_VALUE;
                    room.busy=false;
                    wakeAgain=failure==null && room.wakePending;
                }
                if(failure!=null) {
                    Throwable cause=DocumentRealtimeService.unwrap(failure);
                    boolean resync=cause instanceof RealtimeRequestException e &&
                            (e.getCode()==RealtimeErrorCode.RESYNC_REQUIRED || e.getCode()==RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE);
                    if(resync || room.failures>=5) {
                        log.warn("Document {} delivery failed; reconnect required: {}",id,cause.toString());
                        for(Channel ch:channels(room)) dispatch(ch,h->h.contentFailure(ch.pipeline().context(h),cause));
                    }
                }
                // Queue, not recurse through completed futures. Keep periodic polling and backoff.
                if(wakeAgain && !timer.isShutdown()) {
                    try { timer.execute(()->round(id,room)); } catch(RejectedExecutionException ignored) { }
                }
            });
    }
    private CompletableFuture<Long> drain(long id,long cursor,long target,int batchesLeft,long deadline) {
        return sync.syncOnce(id,cursor,8).thenComposeAsync(next->{
            // 不在 EventLoop 中追赶。只追赶本轮采样的 head，避免持续写入独占执行器。
            // 时间预算仅在批次间检查，不会取消已经开始的 socket 写入。
            if(next<=cursor || next>=target || batchesLeft<=1 || System.nanoTime()>=deadline)
                return CompletableFuture.completedFuture(next);
            return drain(id,next,target,batchesLeft-1,deadline);
        },workers);
    }
    private List<Channel> channels(Room room) { synchronized(room){return List.copyOf(room.channels.values());} }
    private void dispatch(Channel channel,java.util.function.Consumer<RealtimeTextHandler> action) {
        dispatch(channel, false, action);
    }
    private void dispatch(Channel channel,boolean progress,java.util.function.Consumer<RealtimeTextHandler> action) {
        long submitted = System.nanoTime();
        try { channel.eventLoop().execute(()->{
            if(progress) metrics.stageDuration(DocumentMetrics.Stage.PROGRESS_QUEUE,
                    DocumentMetrics.Outcome.SUCCESS, System.nanoTime()-submitted);
            var h=channel.pipeline().get(RealtimeTextHandler.class);
            if(h!=null && channel.isActive()) action.accept(h);
        }); } catch(RejectedExecutionException e) {
            if(progress) metrics.stageDuration(DocumentMetrics.Stage.PROGRESS_QUEUE,
                    DocumentMetrics.Outcome.REJECTED, System.nanoTime()-submitted);
            channel.close();
        }
    }
}
