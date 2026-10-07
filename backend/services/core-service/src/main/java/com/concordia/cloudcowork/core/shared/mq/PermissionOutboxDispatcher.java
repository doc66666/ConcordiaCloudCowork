package com.concordia.cloudcowork.core.shared.mq;

import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.service.PermissionOutboxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

@Component
@ConditionalOnProperty(
        prefix = "app.rocketmq",
        name = "enabled",
        havingValue = "true"
)
public class PermissionOutboxDispatcher {
    private static final Logger log = LoggerFactory.getLogger(PermissionOutboxDispatcher.class);

    private final PermissionOutboxService outboxService;
    private final PermissionOutboxPublisher publisher;
    private final ThreadPoolTaskExecutor executor;
    private final Semaphore workerSlots;
    private final int batchSize;
    private final int retryDelaySeconds;

    public PermissionOutboxDispatcher(PermissionOutboxService outboxService, PermissionOutboxPublisher publisher,
            @Qualifier("permissionOutboxExecutor") ThreadPoolTaskExecutor executor,
            @Value("${outbox.dispatch.batch-size:4}") int batchSize,
            @Value("${outbox.dispatch.retry-delay-seconds:5}") int retryDelaySeconds) {
        if (batchSize < 1 || batchSize > 100) {
            throw new IllegalArgumentException("batchSize must be between 1 and 100");
        }
        if (retryDelaySeconds <= 0) {
            throw new IllegalArgumentException("retryDelaySeconds must be greater than 0");
        }
        this.outboxService = outboxService;
        this.publisher = publisher;
        this.executor = executor;
        this.workerSlots = new Semaphore(executor.getMaxPoolSize());
        this.batchSize = batchSize;
        this.retryDelaySeconds = retryDelaySeconds;
    }

    @Scheduled(fixedDelayString = "${outbox.dispatch.interval-ms:500}",
            initialDelayString = "${outbox.dispatch.initial-delay-ms:5000}")
    public void dispatchOnce() {
        // 非阻塞地预约空闲名额；池满时本轮结束，避免领取后排队等待导致租约过期。
        int reservedSlots = 0;
        while (reservedSlots < batchSize && workerSlots.tryAcquire()) {
            reservedSlots++;
        }
        if (reservedSlots == 0) {
            return;
        }

        List<PermissionOutboxEvent> events;
        try {
            events = outboxService.claimBatch(reservedSlots);
        } catch (RuntimeException e) {
            workerSlots.release(reservedSlots);
            log.error("Permission outbox claim failed; ending this dispatch cycle", e);
            return;
        }
        // 实际可领取记录可能少于预约数量，包括空批次。
        workerSlots.release(reservedSlots - events.size());
        for (PermissionOutboxEvent event : events) {
            try {
                executor.execute(() -> {
                    try {
                        dispatchOne(event);
                    } finally {
                        workerSlots.release();
                    }
                });
            } catch (RejectedExecutionException e) {
                workerSlots.release();
                log.warn("Permission event worker submission rejected, eventId={}", event.getEventId(), e);
                retryLater(event);
            }
        }
    }

    /** 一个工作线程负责一条事件；发送和结果确认保持各自的异常边界。 */
    private void dispatchOne(PermissionOutboxEvent event) {
        String messageId;
        try {
            messageId = publisher.publishPermissionOutbox(event);
        } catch (RuntimeException sendFailure) {
            log.warn("Permission event send failed; scheduling retry, eventId={}, attempt={}",
                    event.getEventId(), event.getAttempts(), sendFailure);
            retryLater(event);
            return;
        }

        // 到这里已拿到 MQ 回执，单独处理数据库确认结果。
        try {
            boolean confirmed = outboxService.markPublished(event.getEventId(), event.getClaimToken());
            if (confirmed) {
                log.info("Permission event published and recorded, eventId={}, messageId={}",
                        event.getEventId(), messageId);
            } else {
                log.warn("MQ confirmed permission event but database confirmation did not match claim or state, eventId={}, messageId={}",
                        event.getEventId(), messageId);
            }
        } catch (RuntimeException confirmationFailure) {
            log.error("MQ confirmed permission event but database confirmation failed; awaiting lease recovery, eventId={}, messageId={}",
                    event.getEventId(), messageId, confirmationFailure);
        }
    }

    private void retryLater(PermissionOutboxEvent event) {
        try {
            boolean scheduled = outboxService.scheduleRetry(
                    event.getEventId(), event.getClaimToken(), retryDelaySeconds);
            if (!scheduled) {
                log.warn("Permission event retry was not scheduled because claim or state changed, eventId={}",
                        event.getEventId());
            }
        } catch (RuntimeException retryFailure) {
            // 回写失败时保留 PROCESSING，由租约过期后的重新领取恢复。
            log.error("Permission event retry update failed; awaiting lease recovery, eventId={}",
                    event.getEventId(), retryFailure);
        }
    }
}
