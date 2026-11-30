package com.concordia.cloudcowork.collaborationservice.monitoring;

import com.concordia.cloudcowork.collaborationservice.model.enums.DocumentRecoveryStatus;
import io.micrometer.core.instrument.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;

/** 低频只读采样共享任务。抓取端点只读取最近一次内存样本，故障不把旧值伪装成零。 */
@Component
@Profile("observability")
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentStoreMetrics {
    private static final Logger log = LoggerFactory.getLogger(DocumentStoreMetrics.class);
    private final JdbcTemplate jdbc;
    private final String scope;
    private final long intervalMs;
    private final Counter failures;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "document-metrics"));
    private volatile Map<String, Double> sample = Map.of();
    private volatile long lastSuccessNanos;
    private volatile boolean latestSampleSucceeded;

    public DocumentStoreMetrics(@Qualifier("documentArchiveDataSource") DataSource dataSource,
            @Value("${app.document-log.scope}") String scope, MeterRegistry registry,
            @Value("${app.document-observability.sample-interval-ms:30000}") long intervalMs) {
        if (intervalMs < 5000 || intervalMs > 300000) throw new IllegalArgumentException("Metrics interval must be 5..300 seconds");
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(2); // 独立 JdbcTemplate，不改变业务查询超时。
        this.scope = scope;
        this.intervalMs = intervalMs;
        for (var status : DocumentRecoveryStatus.values()) {
            Gauge.builder("ccw.document.store.recovery.tasks", this, self -> self.value(status.name()))
                    .tag("status", status.name().toLowerCase(Locale.ROOT))
                    .description("Shared scope task rows by status, including retained terminal history; use max, not sum across nodes")
                    .register(registry);
        }
        Gauge.builder("ccw.document.store.recovery.oldest.seconds", this, self -> self.value("oldest"))
                .description("Age of oldest PENDING or REBUILDING task").register(registry);
        Gauge.builder("ccw.document.store.notifications.pending", this, self -> self.value("notifications"))
                .description("Shared pending notifications; ChatService delivery is not implemented").register(registry);
        Gauge.builder("ccw.document.store.cleanup.pending", this, self -> self.value("cleanup"))
                .description("Shared document cleanup tasks not completed").register(registry);
        Gauge.builder("ccw.document.store.snapshot.lag",this,self->self.value("snapshotLag"))
                .description("Shared durable minus snapshot sequences; use max across nodes, not sum").register(registry);
        Gauge.builder("ccw.document.store.sample.success", this, self -> self.latestSampleSucceeded ? 1 : 0)
                .description("Whether the most recent sample succeeded; zero before first success").register(registry);
        Gauge.builder("ccw.document.store.sample.age.seconds", this, self -> self.lastSuccessNanos == 0
                        ? Double.NaN : (System.nanoTime() - self.lastSuccessNanos) / 1e9)
                .description("Age of last successful sample; NaN before first success").register(registry);
        failures = Counter.builder("ccw.document.store.sample.failures").register(registry);
    }

    @PostConstruct void start() {
        // 节点启动错峰；fixed delay 保证一个实例最多一个采样查询在途，不叠加积压。
        scheduler.scheduleWithFixedDelay(this::sampleOnce, ThreadLocalRandom.current().nextLong(1000), intervalMs, TimeUnit.MILLISECONDS);
    }
    @PreDestroy public void stop() { scheduler.shutdownNow(); }
    private double value(String key) { return sample.getOrDefault(key, Double.NaN); }

    public void sampleOnce() {
        try {
            Map<String, Double> next = new HashMap<>();
            for (var status : DocumentRecoveryStatus.values()) next.put(status.name(), 0d);
            next.put("oldest", 0d); next.put("notifications", 0d); next.put("cleanup", 0d);next.put("snapshotLag",0d);
            jdbc.query("""
                    SELECT status, count(*) AS total,
                        COALESCE(max(EXTRACT(EPOCH FROM (now()-created_at)))
                            FILTER (WHERE status IN ('PENDING','REBUILDING')),0) AS oldest,
                        count(*) FILTER (WHERE notification_pending) AS notifications
                    FROM collaboration.document_recovery WHERE scope=? GROUP BY status
                    UNION ALL
                    SELECT 'CLEANUP',count(*),0,0 FROM collaboration.document_state
                    WHERE scope=? AND deleted AND NOT cleanup_completed
                    UNION ALL
                    SELECT 'SNAPSHOT',COALESCE(sum(archived_seq-snapshot_seq),0),0,0
                    FROM collaboration.document_state WHERE scope=? AND NOT deleted
                    """, (RowCallbackHandler) row -> {
                String status = row.getString("status");
                if ("CLEANUP".equals(status)) next.put("cleanup", row.getDouble("total"));
                else if ("SNAPSHOT".equals(status)) next.put("snapshotLag",row.getDouble("total"));
                else {
                    next.put(status, row.getDouble("total"));
                    next.put("oldest", Math.max(next.get("oldest"), row.getDouble("oldest")));
                    next.put("notifications", next.get("notifications") + row.getDouble("notifications"));
                }
            }, scope, scope,scope);
            sample = Map.copyOf(next);
            lastSuccessNanos = System.nanoTime();
            latestSampleSucceeded = true;
        } catch (RuntimeException error) {
            failures.increment();
            if (latestSampleSucceeded || lastSuccessNanos == 0) log.warn("Document metrics sampling failed; retaining old sample", error);
            latestSampleSucceeded = false;
        }
    }
}
