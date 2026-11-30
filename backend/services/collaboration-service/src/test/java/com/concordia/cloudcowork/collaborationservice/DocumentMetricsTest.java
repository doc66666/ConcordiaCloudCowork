package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.model.enums.*;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentMetricsTest {
    @Test void appendMeasuresDuplicatesFailuresAndNewBytesWithoutExtraStoreCalls() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new DocumentMetrics(registry);
            var logs = mock(DocumentUpdateLogService.class);
            var archive = mock(DocumentArchiveService.class);
            var codec = mock(YjsCodecClient.class);
            var service = new DocumentContentServiceImpl(logs, archive, codec);
            service.setMetrics(metrics);
            var update = new ClientUpdateDto(); update.setPayload(new byte[]{1, 2, 3});
            var accepted = new DocumentUpdateAppendResultDto(); accepted.setStatus(DocumentUpdateAppendStatus.APPENDED);
            var duplicate = new DocumentUpdateAppendResultDto(); duplicate.setStatus(DocumentUpdateAppendStatus.DUPLICATE);
            when(logs.append(update)).thenReturn(accepted, duplicate).thenThrow(new IllegalStateException("Redis unavailable"));
            assertSame(accepted, service.append(update)); assertSame(duplicate, service.append(update));
            assertThrows(IllegalStateException.class, () -> service.append(update));
            assertEquals(1, count(registry, "append", "success"));
            assertEquals(1, count(registry, "append", "duplicate"));
            assertEquals(1, count(registry, "append", "failure"));
            assertEquals(3, registry.get("ccw.document.appended.bytes").counter().count());
            verify(codec, times(3)).validate(update.getPayload());
            verify(logs, times(3)).append(update);
            verifyNoMoreInteractions(logs); verifyNoInteractions(archive);
            assertTrue(registry.getMeters().stream().allMatch(m -> m.getId().getTags().stream()
                    .allMatch(t -> Set.of("operation", "outcome", "reason", "stage", "le").contains(t.getKey()))));
            var stageNames = java.util.Arrays.stream(DocumentMetrics.Stage.values())
                    .map(s -> s.name().toLowerCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.toSet());
            assertTrue(registry.getMeters().stream().flatMap(m -> m.getId().getTags().stream())
                    .filter(t -> t.getKey().equals("stage")).allMatch(t -> stageNames.contains(t.getValue())));
        } finally { registry.close(); }
    }

    @Test void codecRejectionIsMeasuredWithoutCallingRedis() {
        var registry = new SimpleMeterRegistry();
        try {
            var logs = mock(DocumentUpdateLogService.class);
            var codec = mock(YjsCodecClient.class);
            var service = new DocumentContentServiceImpl(logs, mock(DocumentArchiveService.class), codec);
            service.setMetrics(new DocumentMetrics(registry));
            var update = new ClientUpdateDto(); update.setPayload(new byte[]{1});
            doThrow(new IllegalArgumentException("invalid Yjs")).when(codec).validate(any());
            assertThrows(IllegalArgumentException.class, () -> service.append(update));
            assertEquals(1, count(registry, "append", "failure"));
            verifyNoInteractions(logs);
        } finally { registry.close(); }
    }

    @Test void fallbackCountDoesNotTurnAStorageFailureIntoAnEmptySuccess() {
        var registry = new SimpleMeterRegistry();
        try {
            var logs = mock(DocumentUpdateLogService.class);
            var archive = mock(DocumentArchiveService.class);
            var service = new DocumentContentServiceImpl(logs, archive, mock(YjsCodecClient.class));
            service.setMetrics(new DocumentMetrics(registry));
            when(logs.generation(10)).thenReturn("g");
            when(logs.readAfter(10, 2, 8)).thenThrow(new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED, "gap"));
            when(archive.readAfter(10, 2, 8)).thenReturn(List.of());
            assertThrows(RealtimeRequestException.class, () -> service.readAfter(10, 2, 8));
            assertEquals(1, registry.get("ccw.document.archive.fallbacks").counter().count());
        } finally { registry.close(); }
    }

    @Test void asyncBatchMeasuresActualCompletionAndRetainsSlotDespiteCallerCancellation() {
        var registry = new SimpleMeterRegistry();
        try {
            var content = mock(DocumentContentService.class);
            var broadcasts = mock(DocumentUpdateBroadcastService.class);
            var update = new ServerUpdateDto(); update.setServerSeq(1);
            when(content.readAfter(10, 0, 8)).thenReturn(List.of(update));
            var send = new CompletableFuture<Void>();
            when(broadcasts.broadcast(update)).thenReturn(send);
            var sync = new DocumentUpdateSyncServiceImpl(content, broadcasts, Runnable::run, 1);
            sync.setMetrics(new DocumentMetrics(registry));
            var round = sync.syncOnce(10, 0, 8);
            round.cancel(false);
            assertEquals(1, registry.get("ccw.document.sync.inflight").gauge().value());
            assertEquals(0, count(registry, "sync", "success"));
            assertTrue(sync.syncOnce(11, 0, 8).isCompletedExceptionally());
            assertEquals(1, count(registry, "sync", "rejected"));
            send.completeExceptionally(new IllegalStateException("socket failure"));
            assertEquals(1, count(registry, "sync", "failure"));
            assertEquals(0, registry.get("ccw.document.sync.inflight").gauge().value());
            when(content.readAfter(10, 1, 8)).thenReturn(List.of());
            assertEquals(1, sync.syncOnce(10, 1, 8).join());
            assertEquals(1, count(registry, "sync", "success"));
        } finally { registry.close(); }
    }

    @Test void saturatedWorkerRejectsInsteadOfRunningOnCallerAndExportsQueuePressure() throws Exception {
        var registry = new SimpleMeterRegistry();
        try {
            var worker = new ThreadPoolTaskExecutor();
            worker.setCorePoolSize(1); worker.setMaxPoolSize(1); worker.setQueueCapacity(1);
            new DocumentMetrics(registry).workers(DocumentMetrics.Worker.SYNC, worker, 1);
            worker.initialize();
            var running = new CountDownLatch(1); var release = new CountDownLatch(1);
            try {
                worker.execute(() -> {
                    running.countDown();
                    try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                });
                assertTrue(running.await(3, TimeUnit.SECONDS));
                worker.execute(() -> {});
                assertEquals(1, registry.get("ccw.document.worker.active").gauge().value());
                assertEquals(1, registry.get("ccw.document.worker.queued").gauge().value());
                assertThrows(RejectedExecutionException.class, () -> worker.execute(() -> fail("Must not run on caller")));
                assertEquals(1, registry.get("ccw.document.worker.rejected").counter().count());
            } finally { release.countDown(); worker.shutdown(); }
        } finally { registry.close(); }
    }

    @Test void roomMetricsReuseExistingPollAndReleaseStateWhenLastConnectionLeaves() {
        var registry = new SimpleMeterRegistry();
        try {
            var content = mock(DocumentContentService.class);
            var sync = mock(DocumentUpdateSyncService.class);
            var service = new DocumentRealtimeServiceImpl(content, sync, Runnable::run, Runnable::run, 100);
            service.bindMetrics(new DocumentMetrics(registry));
            var channel = new EmbeddedChannel();
            try {
                service.register(10, 0, "g", channel);
                assertEquals(1, registry.get("ccw.document.local.connections").gauge().value());
                assertTrue(Double.isNaN(registry.get("ccw.document.delivery.lag").gauge().value()));
                verifyNoInteractions(content, sync); // 抓取本身不触发 I/O。
                when(content.watermarks(10)).thenReturn(new com.concordia.cloudcowork.collaborationservice.model.dto.DocumentWatermarksDto("g",10,3));
                when(sync.syncOnce(10, 0, 8)).thenReturn(CompletableFuture.completedFuture(8L));
                when(sync.syncOnce(10, 8, 8)).thenReturn(CompletableFuture.completedFuture(10L));
                ReflectionTestUtils.invokeMethod(service, "tick");
                assertEquals(0, registry.get("ccw.document.delivery.lag").gauge().value());
                assertEquals(7, registry.get("ccw.document.archive.lag").gauge().value());
                clearInvocations(content, sync);
                registry.getMeters().forEach(m -> m.measure().forEach(measurement -> measurement.getValue()));
                verifyNoInteractions(content, sync);
                service.unregister(10, channel);
                assertEquals(0, registry.get("ccw.document.local.rooms").gauge().value());
                assertEquals(0, registry.get("ccw.document.local.connections").gauge().value());
                assertEquals(0, registry.get("ccw.document.archive.lag").gauge().value());
            } finally { channel.finishAndReleaseAll(); ReflectionTestUtils.invokeMethod(service, "stop"); }
        } finally { registry.close(); }
    }

    static long count(SimpleMeterRegistry registry, String operation, String outcome) {
        return registry.get("ccw.document.operation").tags("operation", operation, "outcome", outcome).timer().count();
    }
}
