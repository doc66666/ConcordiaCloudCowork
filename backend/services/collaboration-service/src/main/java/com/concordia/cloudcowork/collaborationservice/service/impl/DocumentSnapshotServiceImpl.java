package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSnapshotService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 快照是增量表的派生数据：失败可以重算，不阻塞 durable ACK，不删除原始增量。 */
@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentSnapshotServiceImpl implements DocumentSnapshotService {
    private static final Logger log=LoggerFactory.getLogger(DocumentSnapshotServiceImpl.class);
    private final DocumentArchiveMapper mapper;
    private final YjsCodecClient codec;
    private final TransactionTemplate tx;
    private final long intervalMs;
    @Value("${app.document-log.snapshot-max-updates:4096}")
    private int maxUpdates=4096;
    @Value("${app.document-log.snapshot-max-delta-bytes:4194304}")
    private int maxDeltaBytes=4*1024*1024;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
            r->new Thread(r,"document-snapshot"));

    public DocumentSnapshotServiceImpl(DocumentArchiveMapper mapper,YjsCodecClient codec,
            @Qualifier("documentArchiveTransactions") TransactionTemplate tx,
            @Value("${app.document-log.snapshot-interval-ms:10000}") long intervalMs) {
        if(intervalMs<1000 || intervalMs>300000) throw new IllegalArgumentException("Snapshot interval must be 1..300s");
        this.mapper=mapper;this.codec=codec;this.tx=tx;this.intervalMs=intervalMs;
    }
    @PostConstruct void start() {
        if(maxUpdates<64 || maxUpdates>16384 || maxDeltaBytes<1024*1024 || maxDeltaBytes>4*1024*1024)
            throw new IllegalArgumentException("Snapshot budget must be 64..16384 updates and 1..4 MiB");
        timer.scheduleWithFixedDelay(()->{
            try {
                for(long id:mapper.snapshotsDue()) {
                    try { compactOnce(id); }
                    catch(Exception e) { log.warn("Document {} snapshot deferred; durable updates retained",id,e); }
                }
            } catch(Exception e) { log.warn("Snapshot scheduling unavailable",e); }
        },1000,1000,TimeUnit.MILLISECONDS);
    }
    @PreDestroy void stop() { timer.shutdownNow(); }

    @Override public void compactOnce(long id) {
        // 只在领取时短暂锁行。崩溃后最多 60s 可重领；过期计算由 CAS 拦住，允许少量重复计算。
        DocumentSnapshot base=tx.execute(status->{
            var state=mapper.metadata(id,true,true);
            if(state==null || state.isDeleted() || state.getServerSeq()>=state.getDurableSeq()) return null;
            if(!mapper.deferSnapshotIfDue(id,60000)) return null;
            return mapper.snapshot(id,false,false);
        });
        if(base==null) return;
        long cursor=base.getServerSeq();
        int remainingBytes=maxDeltaBytes,remainingUpdates=maxUpdates;
        byte[] delta=new byte[]{0,0};
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        do {
            var updates=mapper.snapshotUpdates(id,cursor,base.getDurableSeq(),
                    Math.min(64,remainingUpdates),remainingBytes);
            // 剩余预算可能不足以容纳下一条，留待下轮；至少第一次有 1MiB，能装任意合法更新。
            if(updates.isEmpty()) {
                if(cursor==base.getServerSeq()) throw new IllegalStateException("Durable snapshot history is missing");
                break;
            }
            checkContiguous(cursor,updates);
            delta=codec.merge(delta,updates.stream().map(ServerUpdateDto::getPayload).toList());
            cursor=updates.getLast().getServerSeq();
            remainingUpdates-=updates.size();
            remainingBytes-=updates.stream().mapToInt(u->u.getPayload().length).sum();
        } while(cursor<base.getDurableSeq() && remainingUpdates>0 && remainingBytes>0 && System.nanoTime()<deadline);
        // 大的旧快照每轮只参与这一次合并，不再每 32 条重传/重写一次。
        byte[] merged=codec.mergeSnapshots(base.getPayload(),delta);
        mapper.saveSnapshot(id,base.getServerSeq(),base.getRecoveryId(),cursor,merged,intervalMs);
    }

    @Override public byte[] materializeDurable(long id,DocumentSnapshot snapshot) {
        byte[] payload=snapshot.getPayload();
        long cursor=snapshot.getServerSeq();
        while(cursor<snapshot.getDurableSeq()) {
            var updates=mapper.snapshotUpdates(id,cursor,snapshot.getDurableSeq(),64,1024*1024);
            if(updates.isEmpty()) throw new IllegalStateException("Durable archive gap; refusing lossy baseline");
            checkContiguous(cursor,updates);
            payload=codec.merge(payload,updates.stream().map(ServerUpdateDto::getPayload).toList());
            cursor=updates.getLast().getServerSeq();
        }
        // 即使无尾部增量也验证快照，损坏时不进行破坏性恢复。
        return cursor==snapshot.getServerSeq()?codec.merge(payload,List.of()):payload;
    }
    private static void checkContiguous(long cursor,List<ServerUpdateDto> updates) {
        for(var update:updates) if(update.getServerSeq()!=++cursor)
            throw new IllegalStateException("Durable archive gap; refusing incomplete snapshot");
    }
}
