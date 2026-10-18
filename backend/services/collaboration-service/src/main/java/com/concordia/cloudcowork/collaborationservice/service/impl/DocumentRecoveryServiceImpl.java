package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.mapper.*;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.service.*;
import jakarta.annotation.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.*;
import static com.concordia.cloudcowork.collaborationservice.model.enums.DocumentRecoveryStatus.*;

/** 文档级有限恢复：共享 PG 行锁协调，不占 Netty 线程，不根据缺失编号伪造成功记录。 */
@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentRecoveryServiceImpl implements DocumentRecoveryService {
    private static final Logger log=LoggerFactory.getLogger(DocumentRecoveryServiceImpl.class);
    private final DocumentArchiveMapper archive;
    private final DocumentRecoveryMapper tasks;
    private final DocumentUpdateLogService logs;
    private final YjsCodecClient codec;
    private final TransactionTemplate tx;
    private final int maxAttempts;
    private final long retryMs;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(r->new Thread(r,"document-recovery"));
    public DocumentRecoveryServiceImpl(DocumentArchiveMapper archive, DocumentRecoveryMapper tasks,
            DocumentUpdateLogService logs,YjsCodecClient codec,
            @Qualifier("documentArchiveTransactions") TransactionTemplate tx,
            @Value("${app.document-log.recovery-max-attempts:3}") int maxAttempts,
            @Value("${app.document-log.recovery-retry-ms:2000}") long retryMs) {
        if(maxAttempts<1 || maxAttempts>10 || retryMs<100 || retryMs>30000) throw new IllegalArgumentException("Invalid recovery limits");
        this.archive=archive;this.tasks=tasks;this.logs=logs;this.codec=codec;this.tx=tx;this.maxAttempts=maxAttempts;this.retryMs=retryMs;
    }
    @PostConstruct void start() {
        timer.scheduleWithFixedDelay(()->{
            try { for(long id:tasks.due()) { try { runOnce(id); } catch(Exception e) { log.warn("Recovery task {} unavailable",id,e); } } }
            catch(Exception e) { log.warn("Recovery database unavailable",e); }
        },retryMs,retryMs,TimeUnit.MILLISECONDS);
    }
    @PreDestroy void stop() { timer.shutdownNow(); }
    @Override public void request(long id,String reason) {
        tx.executeWithoutResult(status->{
            var snapshot=archive.snapshot(id,true,true);
            if(snapshot!=null && !snapshot.isDeleted() && !tasks.blocked(id)) tasks.request(id,snapshot.getRecoveryId(),reason);
        });
    }
    @Override public void assertReadable(long id) {
        if(tasks.blocked(id)) throw new RealtimeRequestException(RealtimeErrorCode.RECOVERY_IN_PROGRESS,
                "Document recovery is pending or needs attention; keep your local draft");
    }
    @Override public void runOnce(long id) {
        // Phase one commits the recovery marker BEFORE publishing a new Redis generation.
        tx.executeWithoutResult(status->{
            var snapshot=archive.snapshot(id,true,true);
            if(snapshot==null) return;
            var job=tasks.active(id);
            if(job==null) return;
            if(snapshot.isDeleted()) { tasks.update(job,CANCELLED,job.getAttempts(),retryMs);return; }
            if(job.getStatus()!=PENDING) return;
            int attempt=job.getAttempts()+1;
            try {
                if(logs.head(id)==null) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Missing log head");
                logs.readAfter(id,snapshot.getServerSeq(),8);
                tasks.update(job,RESOLVED,attempt,retryMs);
            } catch(RealtimeRequestException e) {
                if(e.getCode()==RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE) { tasks.update(job,CANCELLED,attempt,retryMs);return; }
                if(attempt<maxAttempts) { tasks.update(job,PENDING,attempt,retryMs);return; }
                if(e.getCode()!=RealtimeErrorCode.RESYNC_REQUIRED) { tasks.update(job,FAILED,attempt,retryMs);return; }
                try {
                    // Validate the last durable baseline before any lossy fallback. Do NOT materialize just a string.
                    codec.merge(snapshot.getPayload(),java.util.List.of());
                    tasks.preserveBaseline(job,snapshot.getServerSeq(),snapshot.getPayload());
                    logs.quarantine(id,job.getRecoveryId());
                    tasks.setRecoveryId(id,job.getRecoveryId());
                    tasks.update(job,REBUILDING,0,retryMs);
                } catch(Exception failure) { tasks.update(job,FAILED,attempt,retryMs);log.warn("Cannot prepare document {} recovery",id,failure); }
            } catch(Exception e) { tasks.update(job,attempt>=maxAttempts?FAILED:PENDING,attempt,retryMs); }
        });
        try {
            tx.executeWithoutResult(status->{
                var snapshot=archive.snapshot(id,true,true);
                if(snapshot==null) return;
                var job=tasks.active(id);
                if(job==null || job.getStatus()!=REBUILDING) return;
                if(snapshot.isDeleted()) { tasks.update(job,CANCELLED,job.getAttempts(),retryMs);return; }
                if(logs.head(id)==null) {
                    logs.beginRecovery(id);
                    long cursor=0;
                    while(cursor<snapshot.getServerSeq()) {
                        var batch=archive.readAfter(id,cursor,8);
                        if(batch.isEmpty()) throw new IllegalStateException("Durable archive gap");
                        for(var update:batch) {
                            if(update.getServerSeq()!=cursor+1) throw new IllegalStateException("Durable archive gap");
                            logs.restore(update,update.getServerSeq()>snapshot.getServerSeq()-128);cursor=update.getServerSeq();
                        }
                    }
                    logs.finishRecovery(id,snapshot.getServerSeq());
                }
                if(logs.head(id)!=snapshot.getServerSeq()) throw new IllegalStateException("Recovery head changed");
                tasks.update(job,DEGRADED,job.getAttempts()+1,retryMs);
                // TODO ChatService: deliver notification_pending terminal rows with recovery_id as the idempotency key.
                // Do not mark them delivered before ChatService acknowledges. Current clients see recoveryId on snapshots.
            });
        } catch(Exception failure) {
            tx.executeWithoutResult(status->{
                var snapshot=archive.snapshot(id,true,true);if(snapshot==null)return;
                var job=tasks.active(id);if(job==null || job.getStatus()!=REBUILDING)return;
                int attempts=job.getAttempts()+1;
                tasks.update(job,attempts>=maxAttempts?FAILED:REBUILDING,attempts,retryMs);
            });
            log.warn("Document {} recovery publication failed; bounded retry",id,failure);
        }
    }
}
