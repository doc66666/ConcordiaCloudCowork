package com.concordia.cloudcowork.core.shared.mq;

import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.service.PermissionOutboxService;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PermissionOutboxDispatcherTest {
    @Test void asynchronousBatchRespectsCapacityAndReleasesSlotsAfterCompletion() throws Exception {
        var outbox = mock(PermissionOutboxService.class); var publisher = mock(PermissionOutboxPublisher.class);
        var executor = pool(); var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
        var first = event(); var second = event();
        when(outbox.claimBatch(2)).thenReturn(List.of(first, second), List.of());
        when(outbox.markPublished(any(), any())).thenReturn(true);
        when(publisher.publishPermissionOutbox(any())).thenAnswer(call -> {
            entered.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS)); return "receipt";
        });
        try {
            var dispatcher = new PermissionOutboxDispatcher(outbox, publisher, executor, 10, 5);
            dispatcher.dispatchOnce(); assertTrue(entered.await(2, TimeUnit.SECONDS));
            dispatcher.dispatchOnce(); verify(outbox, times(1)).claimBatch(anyInt());
            release.countDown(); waitIdle(executor);
            dispatcher.dispatchOnce(); verify(outbox, times(2)).claimBatch(2);
            verify(outbox, times(2)).markPublished(any(), any()); verify(outbox, never()).scheduleRetry(any(), any(), anyInt());
        } finally { release.countDown(); executor.shutdown(); }
    }

    @Test void sentButConfirmationFailureDoesNotBecomeSendFailure() throws Exception {
        var outbox = mock(PermissionOutboxService.class); var publisher = mock(PermissionOutboxPublisher.class);
        var executor = pool();
        when(outbox.claimBatch(anyInt())).thenReturn(List.of(event()));
        when(publisher.publishPermissionOutbox(any())).thenReturn("receipt");
        when(outbox.markPublished(any(), any())).thenThrow(new IllegalStateException("Database unavailable"));
        try {
            new PermissionOutboxDispatcher(outbox, publisher, executor, 2, 5).dispatchOnce(); waitIdle(executor);
            verify(outbox).markPublished(any(), any()); verify(outbox, never()).scheduleRetry(any(), any(), anyInt());
        } finally { executor.shutdown(); }
    }

    @Test void rejectedSubmissionAndFailedSendScheduleRetries() throws Exception {
        var outbox = mock(PermissionOutboxService.class); var publisher = mock(PermissionOutboxPublisher.class);
        var executor = pool(); var item = event();
        when(outbox.claimBatch(anyInt())).thenReturn(List.of(item));
        when(outbox.scheduleRetry(any(), any(), anyInt())).thenReturn(true);
        when(publisher.publishPermissionOutbox(any())).thenThrow(new IllegalStateException("MQ unavailable"));
        var dispatcher = new PermissionOutboxDispatcher(outbox, publisher, executor, 2, 5);
        try {
            dispatcher.dispatchOnce(); waitIdle(executor);
            verify(outbox).scheduleRetry(item.getEventId(), item.getClaimToken(), 5);
            executor.shutdown(); dispatcher.dispatchOnce();
            verify(outbox, times(2)).scheduleRetry(item.getEventId(), item.getClaimToken(), 5);
            verify(publisher, times(1)).publishPermissionOutbox(any());
            verify(outbox, never()).markPublished(any(), any());
        } finally { executor.shutdown(); }
    }

    static ThreadPoolTaskExecutor pool() {
        var executor = new ThreadPoolTaskExecutor(); executor.setCorePoolSize(2); executor.setMaxPoolSize(2);
        executor.setQueueCapacity(2); executor.initialize(); return executor;
    }
    static void waitIdle(ThreadPoolTaskExecutor executor) throws Exception {
        // 按任务完成计数等待，避免 getActiveCount 在首次任务启动前短暂为 0。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        long submitted = executor.getThreadPoolExecutor().getTaskCount();
        while (executor.getThreadPoolExecutor().getCompletedTaskCount() < submitted && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(submitted, executor.getThreadPoolExecutor().getCompletedTaskCount());
    }
    static PermissionOutboxEvent event() {
        var event = new PermissionOutboxEvent(); event.setEventId(UUID.randomUUID()); event.setClaimToken(UUID.randomUUID());
        event.setAttempts(1); return event;
    }
}
