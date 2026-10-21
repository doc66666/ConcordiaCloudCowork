package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Operation.ARCHIVE;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Outcome.*;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Stage.*;
import jakarta.annotation.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;

@Service
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentArchiveServiceImpl implements DocumentArchiveService {
    private static final Logger log = LoggerFactory.getLogger(DocumentArchiveServiceImpl.class);
    private final DocumentArchiveMapper mapper;
    private final DocumentUpdateLogService logs;
    private final TransactionTemplate tx;
    private final long intervalMs;
    private DocumentRecoveryService recovery;
    private DocumentMetrics metrics = DocumentMetrics.NOOP;
    @Autowired public void setMetrics(DocumentMetrics metrics) { this.metrics = metrics; }
    @Autowired(required=false) public void setRecovery(DocumentRecoveryService recovery) { this.recovery=recovery; }
    @Value("${app.document-log.archive-max-batches-per-document:8}")
    private int maxBatchesPerDocument=8;
    @Value("${app.document-log.archive-catchup-interval-ms:100}")
    private long catchupIntervalMs=100;
    @Value("${app.document-log.archive-batch-size:32}")
    private int batchSize=32;
    @Value("${app.document-log.archive-max-batch-bytes:1048576}")
    private int maxBatchBytes=1024*1024;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "document-archive"));
    public DocumentArchiveServiceImpl(DocumentArchiveMapper mapper, DocumentUpdateLogService logs,
            @Qualifier("documentArchiveTransactions") TransactionTemplate tx,
            @Value("${app.document-log.archive-interval-ms:1000}") long intervalMs) {
        if (intervalMs < 100) throw new IllegalArgumentException("Archive interval must be >= 100ms");
        this.mapper=mapper; this.logs=logs; this.tx=tx; this.intervalMs=intervalMs;
    }
    @PostConstruct void start() {
        if(batchSize<1 || batchSize>64 || maxBatchBytes<1024*1024 || maxBatchBytes>8*1024*1024)
            throw new IllegalArgumentException("Archive batch must be 1..64 records and 1..8 MiB");
        if(maxBatchesPerDocument<1 || maxBatchesPerDocument>64) throw new IllegalArgumentException("Archive batches must be 1..64");
        if(catchupIntervalMs<100 || catchupIntervalMs>intervalMs)
            throw new IllegalArgumentException("Archive catchup interval must be 100ms..archive interval");
        scheduler.scheduleWithFixedDelay(() -> {
            try { for (long id : mapper.due()) {
                try {
                    // 有积压时一轮追赶多批，但限定每文档预算，避免大文档饿死其他文档。
                    long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(250);
                    for(int batch=0;batch<maxBatchesPerDocument;batch++) {
                        archiveOnce(id);
                        Long head=logs.head(id);
                        if(head==null || logs.archived(id)>=head || System.nanoTime()>=deadline) break;
                    }
                }
                catch(Exception e) {
                    if(e instanceof com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException request) {
                        if(request.getCode()==com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode.RECOVERY_IN_PROGRESS) continue;
                        if(recovery!=null && request.getCode()==com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode.RESYNC_REQUIRED)
                            recovery.request(id,"Archive log gap");
                    }
                    log.warn("Document {} archive failed; will retry",id,e);
                }
            } }
            catch (Exception e) { log.warn("Document archive round failed; will retry", e); }
        }, intervalMs, catchupIntervalMs, TimeUnit.MILLISECONDS);
    }
    @PreDestroy void stop() { scheduler.shutdownNow(); }
    @Override public DocumentSnapshot initialize(long id) {
        return tx.execute(status -> {
            mapper.create(id);
            var snapshot=mapper.snapshot(id,true,false);
            if(snapshot.isDeleted()) throw DocumentUpdateLogServiceImpl.documentDeleted();
            if(recovery!=null) recovery.assertReadable(id);
            if (logs.head(id)==null) {
                logs.beginRecovery(id);
                long cursor=0;
                while (cursor < snapshot.getDurableSeq()) {
                    var batch=mapper.readAfter(id,cursor,8);
                    if (batch.isEmpty()) throw new IllegalStateException("Archive has a gap");
                    for (var update:batch) {
                        if (update.getServerSeq()!=cursor+1) throw new IllegalStateException("Archive has a gap");
                        logs.restore(update,update.getServerSeq()>snapshot.getDurableSeq()-128);
                        cursor=update.getServerSeq();
                    }
                }
                logs.finishRecovery(id,snapshot.getDurableSeq());
            }
            if (logs.head(id)<snapshot.getDurableSeq()) throw new IllegalStateException("Redis is behind archive; offline recovery required");
            snapshot.setGeneration(logs.generation(id));
            return snapshot;
        });
    }
    @Override public List<ServerUpdateDto> readAfter(long id,long after,int count) { return mapper.readAfter(id,after,count); }
    @Override public void archiveOnce(long id) {
        long started = System.nanoTime();
        try {
            archiveAndPublish(id);
            metrics.finish(ARCHIVE, SUCCESS, started);
        } catch (RuntimeException error) {
            metrics.finish(ARCHIVE, FAILURE, started);
            throw error;
        }
    }
    private void archiveAndPublish(long id) {
        int[] committedUpdates = {0};
        // 行锁只串行同一文档的归档/恢复，多个服务实例 SKIP LOCKED 分工，不参与在线追加。
        archiveTransaction(() -> {
            var snapshot=mapper.metadata(id,true,true);
            if(snapshot==null || snapshot.isDeleted()) return;
            if(recovery!=null) recovery.assertReadable(id);
            Long head=logs.head(id);
            if(head==null) {
                if(recovery!=null) recovery.request(id,"Missing log head");
                mapper.defer(id,intervalMs); return; // 缺失日志不当作空历史。
            }
            var updates=metrics.measure(ARCHIVE_READ,
                    () -> logs.readForArchive(id,snapshot.getDurableSeq(),batchSize,maxBatchBytes));
            if(!updates.isEmpty()) {
                mapper.saveUpdates(id,updates);
                committedUpdates[0] = updates.size();
            }
            long archived=updates.isEmpty()?snapshot.getDurableSeq():updates.getLast().getServerSeq();
            // 空闲文档仍按正常周期检查；有积压则较快重访，不让每一小批都多等一秒。
            mapper.defer(id,archived<head?catchupIntervalMs:intervalMs);
        });
        // execute 返回才代表提交成功；Redis 水位发布失败也不能抹去已提交的事实。
        metrics.archivedUpdates(committedUpdates[0]);
        // 必须在事务提交后公布耐久水位。再次取行锁，避免旧归档者晚到覆盖较新水位。
        metrics.measure(WATERMARK_PUBLISH_TRANSACTION, () -> {
            tx.executeWithoutResult(status -> {
                var current=mapper.metadata(id,true,true);
                if(current!=null && !current.isDeleted()) {
                    if(recovery!=null) recovery.assertReadable(id);
                    if(logs.head(id)!=null) logs.markArchived(id,current.getDurableSeq());
                }
            });
            return null;
        });
    }

    /** 包住原有事务，不改变锁、提交或回滚次序。callback 结束到 execute 返回包含实际 commit 和清理。 */
    private void archiveTransaction(Runnable action) {
        long started = System.nanoTime();
        long[] commitStarted = {0};
        var outcome = FAILURE;
        try {
            tx.executeWithoutResult(status -> {
                action.run();
                commitStarted[0] = System.nanoTime();
            });
            outcome = SUCCESS;
        } finally {
            long finished = System.nanoTime();
            metrics.stageDuration(ARCHIVE_TRANSACTION, outcome, finished - started);
            // 业务回调失败时发生 rollback，不能把 rollback 耗时伪装成 commit。
            if (commitStarted[0] != 0) metrics.stageDuration(ARCHIVE_COMMIT, outcome, finished - commitStarted[0]);
        }
    }
}
