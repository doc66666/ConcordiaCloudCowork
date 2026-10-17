package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.service.*;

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
    private final long pollMs;
    private final ConcurrentHashMap<Long,Room> rooms=new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"document-pump"));
    private static class Room {
        final Map<ChannelId,Channel> channels=new HashMap<>();
        long cursor,rewind=Long.MAX_VALUE,nextAttempt;
        int failures;
        boolean busy;
        final String generation;
        Room(long cursor,String generation) { this.cursor=cursor; this.generation=generation; }
    }
    public DocumentRealtimeServiceImpl(DocumentContentService content,DocumentUpdateSyncService sync,
            @Qualifier("documentUpdateSyncWorkers") Executor workers,
            @Value("${app.document-log.poll-interval-ms:100}") long pollMs) {
        if(pollMs<20) throw new IllegalArgumentException("Poll interval must be >=20ms");
        this.content=content; this.sync=sync; this.workers=workers; this.pollMs=pollMs;
    }
    public DocumentContentService content() { return content; }
    public <T> CompletableFuture<T> work(Supplier<T> action) {
        try { return CompletableFuture.supplyAsync(action,workers); }
        catch(RuntimeException e) { return CompletableFuture.failedFuture(e); }
    }
    @PostConstruct void start() { timer.scheduleWithFixedDelay(this::tick,pollMs,pollMs,TimeUnit.MILLISECONDS); }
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
    private void round(long id,Room room) {
        final long cursor;
        synchronized(room) {
            if(room.busy || room.channels.isEmpty() || room.nextAttempt>System.nanoTime()) return;
            room.busy=true; cursor=room.cursor;
        }
        work(()->{
            if(!room.generation.equals(content.generation(id))) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed");
            long[] marks={content.head(id),content.archived(id)};
            if(!room.generation.equals(content.generation(id))) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed");
            return marks;
        })
            .thenCompose(watermarks->{
                if(watermarks[0]<cursor) return CompletableFuture.<Long>failedFuture(
                    new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed; reconnect"));
                return sync.syncOnce(id,cursor,8).thenApply(next->{
                    for(Channel channel:channels(room)) dispatch(channel,h->h.contentProgress(channel.pipeline().context(h),watermarks[0],watermarks[1],room.generation));
                    return next;
                });
            }).whenComplete((next,failure)->{
                synchronized(room) {
                    if(failure==null) { room.cursor=Math.min(next,room.rewind); room.failures=0; }
                    else {
                        room.cursor=Math.min(room.cursor,room.rewind);
                        room.failures++;
                        room.nextAttempt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.min(2000,100L<<Math.min(room.failures,4)));
                    }
                    room.rewind=Long.MAX_VALUE;
                    room.busy=false;
                }
                if(failure!=null) {
                    Throwable cause=DocumentRealtimeService.unwrap(failure);
                    boolean resync=cause instanceof RealtimeRequestException e && e.getCode()==RealtimeErrorCode.RESYNC_REQUIRED;
                    if(resync || room.failures>=5) {
                        log.warn("Document {} delivery failed; reconnect required: {}",id,cause.toString());
                        for(Channel ch:channels(room)) dispatch(ch,h->h.contentFailure(ch.pipeline().context(h),cause));
                    }
                }
            });
    }
    private List<Channel> channels(Room room) { synchronized(room){return List.copyOf(room.channels.values());} }
    private void dispatch(Channel channel,java.util.function.Consumer<RealtimeTextHandler> action) {
        try { channel.eventLoop().execute(()->{
            var h=channel.pipeline().get(RealtimeTextHandler.class);
            if(h!=null && channel.isActive()) action.accept(h);
        }); } catch(RejectedExecutionException e) { channel.close(); }
    }
}
