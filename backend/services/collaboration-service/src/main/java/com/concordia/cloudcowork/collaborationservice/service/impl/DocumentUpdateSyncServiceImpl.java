package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateBroadcastService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentContentService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateSyncService;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Operation.SYNC;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Outcome.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;

@Service
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentUpdateSyncServiceImpl implements DocumentUpdateSyncService {
    private final DocumentContentService logs;
    private final DocumentUpdateBroadcastService broadcasts;
    private final Executor workers;
    private final Semaphore batchSlots;
    private final ConcurrentHashMap<Long, Boolean> inFlightDocuments = new ConcurrentHashMap<>();
    private DocumentMetrics metrics = DocumentMetrics.NOOP;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(DocumentMetrics metrics) {
        this.metrics = metrics;
        metrics.gauge("ccw.document.sync.inflight", "Local in-flight document batches", inFlightDocuments::size);
    }

    public DocumentUpdateSyncServiceImpl(DocumentContentService logs,
            DocumentUpdateBroadcastService broadcasts,
            @Qualifier("documentUpdateSyncWorkers") Executor workers,
            @Value("${app.document-log.sync-max-in-flight:8}") int maxInFlight) {
        if (maxInFlight < 1 || maxInFlight > 32) throw new IllegalArgumentException("Max in-flight batches must be 1..32");
        this.logs = logs;
        this.broadcasts = broadcasts;
        this.workers = workers;
        this.batchSlots = new Semaphore(maxInFlight);
    }

    @Override
    public CompletableFuture<Long> syncOnce(long documentId, long afterServerSeq, int batchSize) {
        long started = System.nanoTime();
        if (documentId <= 0 || afterServerSeq < 0 || batchSize < 1 || batchSize > 8) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid document synchronization request"));
        }
        // 一个节点内，同一文档只允许一轮在途，避免两个读取任务交错广播。
        if (inFlightDocuments.putIfAbsent(documentId, Boolean.TRUE) != null) {
            metrics.finish(SYNC, REJECTED, started);
            return CompletableFuture.failedFuture(new RealtimeRequestException(RealtimeErrorCode.SERVER_OVERLOADED,
                    "Document synchronization is already in progress"));
        }
        if (!batchSlots.tryAcquire()) {
            inFlightDocuments.remove(documentId);
            metrics.finish(SYNC, REJECTED, started);
            return CompletableFuture.failedFuture(new RealtimeRequestException(RealtimeErrorCode.SERVER_OVERLOADED,
                    "Document synchronization workers are busy"));
        }
        try {
            // 同步 Redis 读取放到工作线程；本方法立即返回，不阻塞 Netty I/O 线程。
            var round = CompletableFuture.supplyAsync(
                    () -> logs.readAfter(documentId, afterServerSeq, batchSize), workers)
                    .thenCompose(updates -> broadcastBatch(updates, afterServerSeq));
            // 名额覆盖完整在途批次，而不仅是读取阶段，避免大量批次读出后积压在发送队列里。
            var released = round.whenComplete((cursor, failure) -> {
                inFlightDocuments.remove(documentId);
                batchSlots.release();
                metrics.finish(SYNC, failure == null ? SUCCESS : FAILURE, started);
            });
            // 调用者取消/提前完成返回 Future，不能使真实批次提前释放名额或跳过清理。
            // 下一批可能在完成回调中立即启动，因此对外完成必须晚于名额清理。
            return released.copy();
        } catch (RuntimeException e) {
            inFlightDocuments.remove(documentId);
            batchSlots.release();
            metrics.finish(SYNC, FAILURE, started);
            return CompletableFuture.failedFuture(e);
        }
    }

    /** 按日志顺序广播一个批次；全部成功才返回最终游标，不修改外部节点状态。 */
    private CompletableFuture<Long> broadcastBatch(List<ServerUpdateDto> updates, long initialCursor) {
        // 空批保持原游标；readAfter 已保证 updates 按 serverSeq 连续递增。
        CompletableFuture<Long> progress = CompletableFuture.completedFuture(initialCursor);
        for (ServerUpdateDto update : updates) {
            // 上一条派送完成才发送下一条；编码仍在工作线程执行，不占用 Netty 回调线程。
            progress = progress.thenComposeAsync(
                    previousCursor -> broadcasts.broadcast(update)
                            .thenApply(ignored -> update.getServerSeq()),
                    workers);
        }
        // 失败沿链传播，后续更新不再发送。外层保留旧游标，重试可能重复投递已成功的更新。
        return progress;
    }
}
