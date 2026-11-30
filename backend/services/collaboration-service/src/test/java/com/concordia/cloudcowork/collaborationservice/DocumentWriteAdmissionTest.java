package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentRealtimeServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentWriteAdmissionTest {
    private DocumentRealtimeServiceImpl service(Executor executor) {
        return new DocumentRealtimeServiceImpl(mock(DocumentContentService.class),mock(DocumentUpdateSyncService.class),Runnable::run,executor,100);
    }
    @Test void queuedAndRunningPayloadsShareByteBudgetAndCallerCancellationCannotReleaseItEarly() {
        var queue=new ArrayDeque<Runnable>();var service=service(queue::add);
        var registry=new SimpleMeterRegistry();service.bindMetrics(new DocumentMetrics(registry));
        ReflectionTestUtils.setField(service,"maxPendingWriteBytes",4L);
        try {
            var executed=new AtomicBoolean();var first=service.write(4,()->{executed.set(true);return 1;});
            assertTrue(first.cancel(false));
            assertTrue(service.write(1,()->fail("Over-budget work must not execute")).isCompletedExceptionally());
            assertEquals(4,registry.get("ccw.document.write.pending.bytes").gauge().value());
            queue.remove().run();assertTrue(executed.get());
            assertEquals(0,registry.get("ccw.document.write.pending.bytes").gauge().value());
            assertEquals(1,registry.get("ccw.document.write.admission.rejected").tag("reason","byte_budget").counter().count());
        } finally { ReflectionTestUtils.invokeMethod(service,"stop");registry.close(); }
    }
    @Test void expiredQueuedTaskDoesNotCallBusinessCodeAndReleasesBudget() {
        var queue=new ArrayDeque<Runnable>();var service=service(queue::add);
        var registry=new SimpleMeterRegistry();service.bindMetrics(new DocumentMetrics(registry));
        // Force an expired deadline without a wall-clock sleep in the test.
        ReflectionTestUtils.setField(service,"maxWriteQueueWaitMs",-1L);
        try {
            var result=service.write(16,()->fail("Expired write must not reach Redis"));queue.remove().run();
            assertInstanceOf(RealtimeRequestException.class,assertThrows(CompletionException.class,result::join).getCause());
            assertEquals(0,registry.get("ccw.document.write.pending.bytes").gauge().value());
            assertEquals(1,registry.get("ccw.document.write.admission.rejected").tag("reason","queue_deadline").counter().count());
            assertEquals(1,registry.get("ccw.document.write.queue.wait").timer().count());
        } finally { ReflectionTestUtils.invokeMethod(service,"stop");registry.close(); }
    }
    @Test void executorRejectionAndBusinessFailureBothReleaseBudget() {
        var registry=new SimpleMeterRegistry();
        var rejected=service(task->{throw new RejectedExecutionException();});rejected.bindMetrics(new DocumentMetrics(registry));
        try {
            assertTrue(rejected.write(8,()->0).isCompletedExceptionally());
            assertEquals(0,registry.get("ccw.document.write.pending.bytes").gauge().value());
        } finally { ReflectionTestUtils.invokeMethod(rejected,"stop");registry.close(); }
        var queue=new ArrayDeque<Runnable>();var failed=service(queue::add);
        ReflectionTestUtils.setField(failed,"maxPendingWriteBytes",8L);
        try {
            var result=failed.write(8,()->{throw new IllegalStateException();});queue.remove().run();
            assertTrue(result.isCompletedExceptionally());
            var next=failed.write(8,()->7);queue.remove().run();assertEquals(7,next.join());
        } finally { ReflectionTestUtils.invokeMethod(failed,"stop"); }
    }
    @Test void finiteQueueAbsorbsSixtyEightSmallWritesButStillRejectsSustainedOverload() throws Exception {
        var pool=new ThreadPoolExecutor(4,4,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(64));
        var service=service(pool);ReflectionTestUtils.setField(service,"maxWriteQueueWaitMs",5000L);
        var occupied=new CountDownLatch(4);var release=new CountDownLatch(1);
        try {
            var futures=new ArrayList<CompletableFuture<Integer>>();
            for(int i=0;i<4;i++) futures.add(service.write(32,()->{occupied.countDown();try {release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}return 1;}));
            assertTrue(occupied.await(2,TimeUnit.SECONDS));
            for(int i=0;i<64;i++) futures.add(service.write(32,()->1));
            assertTrue(futures.stream().noneMatch(CompletableFuture::isCompletedExceptionally));
            assertTrue(service.write(32,()->fail("Full queue must not run on caller")).isCompletedExceptionally());
            release.countDown();CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(3,TimeUnit.SECONDS);
        } finally { release.countDown();pool.shutdownNow();ReflectionTestUtils.invokeMethod(service,"stop"); }
    }
}
