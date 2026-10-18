package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.service.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.concurrent.*;

@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentDeletionServiceImpl implements DocumentDeletionService {
    private static final Logger log = LoggerFactory.getLogger(DocumentDeletionServiceImpl.class);
    private final DocumentArchiveMapper mapper;
    private final DocumentUpdateLogService logs;
    private final DocumentSessionService sessions;
    private final TransactionTemplate tx;
    private final Executor workers;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "document-cleanup"));
    @Value("${app.document-log.cleanup-interval-ms:1000}")
    private long intervalMs = 1000;
    @Value("${app.document-log.cleanup-batch-size:256}")
    private int batchSize = 256;

    public DocumentDeletionServiceImpl(DocumentArchiveMapper mapper,DocumentUpdateLogService logs,
            DocumentSessionService sessions,@Qualifier("documentArchiveTransactions") TransactionTemplate tx,
            @Qualifier("documentUpdateSyncWorkers") Executor workers) {
        this.mapper = mapper;
        this.logs = logs;
        this.sessions = sessions;
        this.tx = tx;
        this.workers = workers;
    }
    @PostConstruct
    void start() {
        if (intervalMs < 100 || batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("Invalid cleanup limits");
        }
        timer.scheduleWithFixedDelay(this::cleanupPending, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void cleanupPending() {
        try {
            for (long id : mapper.pendingCleanup()) {
                try {
                    cleanupOnce(id);
                } catch (Exception error) {
                    log.warn("Document {} cleanup failed; durable task retained", id, error);
                }
            }
        } catch (Exception error) {
            log.warn("Document cleanup scan failed; will retry", error);
        }
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    @Override
    public CompletableFuture<Void> delete(long id) {
        if (id <= 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Positive document ID required"));
        }
        try {
            return CompletableFuture.runAsync(() -> {
                // 与恢复/归档共用 PG 文档行锁，旧 initialize/markArchived 不能在墓碑后复活数据。
                tx.executeWithoutResult(status -> {
                    mapper.create(id);
                    mapper.snapshot(id,true,false);
                    mapper.markDeleted(id);
                });
                // PG 先提交永久意图。此步失败时 MQ 重试，后台也会补做，不丢清理任务。
                logs.deleteDocument(id);
            }, workers).thenCompose(ignored -> closeLocal(id));
        } catch (RejectedExecutionException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private CompletableFuture<Void> closeLocal(long id) {
        var tasks = new ArrayList<CompletableFuture<Void>>();
        for (var channel : sessions.findParticipants(id)) {
            var task = new CompletableFuture<Void>();
            tasks.add(task);
            try {
                channel.eventLoop().execute(() -> {
                    try {
                        var ctx = channel.pipeline().context(RealtimeTextHandler.class);
                        if (channel.isActive() && ctx != null && !ctx.isRemoved()) {
                            ((RealtimeTextHandler) ctx.handler()).contentFailure(
                                    ctx, DocumentUpdateLogServiceImpl.documentDeleted());
                        }
                        // 等待本机 close 完成后才 ACK；不要求远端浏览器已处理 Close 帧。
                        channel.close().addListener(result -> {
                            if (result.isSuccess()) task.complete(null);
                            else task.completeExceptionally(result.cause());
                        });
                    } catch (Exception error) {
                        task.completeExceptionally(error);
                    }
                });
            } catch (RejectedExecutionException error) {
                task.completeExceptionally(error);
            }
        }
        return CompletableFuture.allOf(tasks.toArray(new CompletableFuture<?>[0]));
    }
    @Override
    public void cleanupOnce(long id) {
        tx.executeWithoutResult(status -> {
            var state = mapper.snapshot(id, true, true);
            if (state == null || !state.isDeleted()) return;
            // 在删除数据库正文前，确保共享 Redis 禁写已经安装；失败回滚，保持可重试。
            logs.deleteDocument(id);
            int deleted = mapper.deleteUpdateBatch(id, batchSize);
            mapper.defer(id, intervalMs);
            if (deleted < batchSize) mapper.completeCleanup(id);
        });
    }
}
