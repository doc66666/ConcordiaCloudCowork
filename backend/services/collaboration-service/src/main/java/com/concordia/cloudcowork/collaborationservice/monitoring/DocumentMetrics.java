package com.concordia.cloudcowork.collaborationservice.monitoring;

import io.micrometer.core.instrument.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;

/** 只做进程内计量，不访问存储。标签只能来自固定枚举，禁止用户/文档 ID、异常消息。 */
@Component
public class DocumentMetrics {
    public enum Operation { APPEND, SYNC, ARCHIVE }
    public enum Outcome { SUCCESS, DUPLICATE, FAILURE, REJECTED }
    public enum Worker { SYNC, WRITE, PRESENCE }
    public enum WriteRejection { BYTE_BUDGET, QUEUE_DEADLINE }
    public static final DocumentMetrics NOOP = new DocumentMetrics(null);

    private final MeterRegistry registry;
    private final EnumMap<Operation, EnumMap<Outcome, Timer>> operations = new EnumMap<>(Operation.class);
    private final Counter appendedBytes;
    private final Counter archivedUpdates;
    private final Counter archiveFallbacks;
    private final Timer writeQueueWait;
    private final EnumMap<WriteRejection,Counter> writeRejections=new EnumMap<>(WriteRejection.class);

    public DocumentMetrics(MeterRegistry registry) {
        this.registry = registry;
        if (registry == null) {
            appendedBytes = archivedUpdates = archiveFallbacks = null;
            writeQueueWait=null;
            return;
        }
        writeQueueWait=Timer.builder("ccw.document.write.queue.wait")
                .description("Time from write submission to worker start, including expired tasks")
                .serviceLevelObjectives(Duration.ofMillis(5),Duration.ofMillis(20),Duration.ofMillis(100),
                        Duration.ofMillis(250),Duration.ofMillis(500)).register(registry);
        for(var reason:WriteRejection.values()) writeRejections.put(reason,
                Counter.builder("ccw.document.write.admission.rejected").tag("reason",label(reason)).register(registry));
        for (Operation operation : Operation.values()) {
            var outcomes = new EnumMap<Outcome, Timer>(Outcome.class);
            for (Outcome outcome : Outcome.values()) {
                outcomes.put(outcome, Timer.builder("ccw.document.operation")
                        .description("Server-side operation latency; not browser end-to-end or durable-save latency")
                        .tags("operation", label(operation), "outcome", label(outcome))
                        .serviceLevelObjectives(Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofMillis(100),
                                Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(10))
                        .register(registry));
            }
            operations.put(operation, outcomes);
        }
        appendedBytes = Counter.builder("ccw.document.appended.bytes")
                .description("New payload bytes accepted by Redis, excluding duplicates; not durable bytes")
                .baseUnit("bytes").register(registry);
        archivedUpdates = Counter.builder("ccw.document.archived.updates")
                .description("Raw updates committed to PostgreSQL by this node").register(registry);
        archiveFallbacks = Counter.builder("ccw.document.archive.fallbacks")
                .description("Delivery reads falling back from Redis to PostgreSQL").register(registry);
    }

    public void finish(Operation operation, Outcome outcome, long startedNanos) {
        if (registry != null) operations.get(operation).get(outcome)
                .record(Math.max(0, System.nanoTime() - startedNanos), TimeUnit.NANOSECONDS);
    }
    public void appendedBytes(int bytes) { if (registry != null) appendedBytes.increment(bytes); }
    public void archivedUpdates(int count) { if (registry != null) archivedUpdates.increment(count); }
    public void archiveFallback() { if (registry != null) archiveFallbacks.increment(); }
    public void writeQueueWait(long nanos) { if(registry!=null) writeQueueWait.record(Math.max(0,nanos),TimeUnit.NANOSECONDS); }
    public void writeAdmissionRejected(WriteRejection reason) { if(registry!=null) writeRejections.get(reason).increment(); }

    public void gauge(String name, String description, DoubleSupplier value) {
        if (registry != null) Gauge.builder(name, value, DoubleSupplier::getAsDouble)
                .description(description).strongReference(true).register(registry);
    }

    public void workers(Worker worker, ThreadPoolTaskExecutor executor, int queueCapacity) {
        if (registry == null) return;
        String name = label(worker);
        Gauge.builder("ccw.document.worker.active", executor, ThreadPoolTaskExecutor::getActiveCount)
                .tag("worker", name).register(registry);
        Gauge.builder("ccw.document.worker.queued", executor, ThreadPoolTaskExecutor::getQueueSize)
                .tag("worker", name).register(registry);
        Gauge.builder("ccw.document.worker.queue.capacity", () -> queueCapacity)
                .tag("worker", name).register(registry);
        Counter rejected = Counter.builder("ccw.document.worker.rejected").tag("worker", name).register(registry);
        executor.setRejectedExecutionHandler((task, pool) -> {
            rejected.increment();
            // 保持原来的 AbortPolicy 语义，绝不退回 Netty EventLoop 执行。
            throw new RejectedExecutionException("Document worker capacity exhausted");
        });
    }

    private static String label(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
}
