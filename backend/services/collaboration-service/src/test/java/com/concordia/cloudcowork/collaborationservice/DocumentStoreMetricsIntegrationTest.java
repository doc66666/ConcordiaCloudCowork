package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.config.DocumentArchiveConfig;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentRecoveryMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.monitoring.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentArchiveServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.*;
import java.util.UUID;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real PostgreSQL/Redis/codec, random scope; never resets or modifies business documents. */
@EnabledIfEnvironmentVariable(named = "COLLAB_CONTENT_IT", matches = "true")
class DocumentStoreMetricsIntegrationTest {
    DocumentContentClusterTest f;
    SimpleMeterRegistry registry;
    DocumentStoreMetrics sampler;
    AtomicBoolean offline = new AtomicBoolean();
    AtomicInteger connections = new AtomicInteger();

    @BeforeEach void setup() {
        f = new DocumentContentClusterTest(); f.setup();
        registry = new SimpleMeterRegistry();
        sampler = new DocumentStoreMetrics(new AbstractDataSource() {
            @Override public Connection getConnection() throws SQLException {
                connections.incrementAndGet();
                if (offline.get()) throw new SQLException("Injected metrics-only connection failure");
                return f.ds.getConnection();
            }
            @Override public Connection getConnection(String username, String password) throws SQLException { return getConnection(); }
        }, f.scope, registry, 30000);
    }
    @AfterEach void cleanup() {
        if (sampler != null) sampler.stop();
        if (registry != null) registry.close();
        if (f != null) f.cleanup();
    }

    @Test void sharedCountsRemainScopeIsolatedAndScrapingNeverQueriesDatabase() {
        assertTrue(Double.isNaN(gauge("ccw.document.store.cleanup.pending")));
        assertTrue(Double.isNaN(gauge("ccw.document.store.sample.age.seconds")));
        var tasks = new DocumentRecoveryMapper(f.jdbc, f.scope);
        for (long id = 10; id <= 12; id++) {
            f.documentIds.add(id); f.content.initialize(id); tasks.request(id, "0", "test-only");
        }
        f.jdbc.update("UPDATE collaboration.document_recovery SET created_at=now()-interval '60 seconds' WHERE scope=?", f.scope);
        f.jdbc.update("UPDATE collaboration.document_recovery SET status='DEGRADED',notification_pending=true WHERE scope=? AND document_id=11", f.scope);
        f.jdbc.update("UPDATE collaboration.document_recovery SET status='FAILED',notification_pending=true WHERE scope=? AND document_id=12", f.scope);
        f.jdbc.update("UPDATE collaboration.document_state SET deleted=true WHERE scope=? AND document_id=12", f.scope);
        sampler.sampleOnce();
        assertEquals(1, recovery("pending")); assertEquals(1, recovery("failed"));
        assertEquals(1, recovery("degraded")); assertEquals(0, recovery("rebuilding"));
        assertEquals(2, gauge("ccw.document.store.notifications.pending"));
        assertEquals(1, gauge("ccw.document.store.cleanup.pending"));
        assertTrue(gauge("ccw.document.store.recovery.oldest.seconds") >= 60);
        assertEquals(1, gauge("ccw.document.store.sample.success"));
        int calls = connections.get();
        for (int i = 0; i < 10; i++) registry.getMeters().forEach(m -> m.measure().forEach(v -> v.getValue()));
        assertEquals(calls, connections.get());
        // Second node reports the same shared facts, not a second set of tasks.
        var otherRegistry = new SimpleMeterRegistry();
        try {
            var other = new DocumentStoreMetrics(f.ds, f.scope, otherRegistry, 30000);
            try {
                other.sampleOnce();
                assertEquals(1, otherRegistry.get("ccw.document.store.recovery.tasks").tag("status", "failed").gauge().value());
            } finally { other.stop(); }
        } finally { otherRegistry.close(); }
    }

    @Test void sampleFailureRetainsLastKnownValueAndSignalsStalenessThenRecovers() {
        f.content.initialize(10);
        new DocumentRecoveryMapper(f.jdbc, f.scope).request(10, "0", "test-only");
        sampler.sampleOnce(); assertEquals(1, recovery("pending"));
        offline.set(true); sampler.sampleOnce();
        assertEquals(1, recovery("pending"), "Do not report no backlog when database is unavailable");
        assertEquals(0, gauge("ccw.document.store.sample.success"));
        assertEquals(1, registry.get("ccw.document.store.sample.failures").counter().count());
        offline.set(false);
        f.jdbc.update("UPDATE collaboration.document_recovery SET status='RESOLVED' WHERE scope=?", f.scope);
        sampler.sampleOnce();
        assertEquals(0, recovery("pending")); assertEquals(1, recovery("resolved"));
        assertEquals(1, gauge("ccw.document.store.sample.success"));
    }

    @Test void failedFirstSampleIsUnknownRatherThanZero() {
        offline.set(true); sampler.sampleOnce();
        assertTrue(Double.isNaN(recovery("failed")));
        assertTrue(Double.isNaN(gauge("ccw.document.store.sample.age.seconds")));
        assertEquals(0, gauge("ccw.document.store.sample.success"));
    }

    @Test void archiveCountersFollowSqlCommitEvenWhenWatermarkPublicationFailsAndRetryDoesNotDoubleCount() {
        var metrics = new DocumentMetrics(registry); f.content.setMetrics(metrics);
        String generation = f.content.initialize(10).getGeneration();
        var update = new ClientUpdateDto(); update.setDocumentId(10); update.setClientSeq(1);
        update.setClientInstanceId(UUID.randomUUID().toString()); update.setGeneration(generation);
        update.setPayload(DocumentContentClusterTest.ALPHA);
        f.content.append(update); f.content.append(update);
        assertEquals(1, DocumentMetricsTest.count(registry, "append", "success"));
        assertEquals(1, DocumentMetricsTest.count(registry, "append", "duplicate"));
        var logs = spy(f.logs);var mapper=spy(f.mapper);
        var archive = new DocumentArchiveServiceImpl(mapper, logs,
                new DocumentArchiveConfig().documentArchiveTransactions(f.ds), 1000);
        archive.setMetrics(metrics);
        try {
            doThrow(new IllegalStateException("SQL offline")).when(mapper).saveUpdates(anyLong(),anyList());
            assertThrows(IllegalStateException.class, () -> archive.archiveOnce(10));
            assertEquals(0, registry.get("ccw.document.archived.updates").counter().count());
            assertEquals(0, f.mapper.metadata(10, false, false).getDurableSeq());
            doCallRealMethod().when(mapper).saveUpdates(anyLong(),anyList());
            doThrow(new IllegalStateException("watermark publication failed")).when(logs).markArchived(10, 1);
            assertThrows(IllegalStateException.class, () -> archive.archiveOnce(10));
            assertEquals(1, registry.get("ccw.document.archived.updates").counter().count());
            assertEquals(1, f.mapper.metadata(10, false, false).getDurableSeq());
            assertEquals(0, f.logs.archived(10));
            doCallRealMethod().when(logs).markArchived(10, 1);
            archive.archiveOnce(10);
            assertEquals(1, f.logs.archived(10));
            assertEquals(1, registry.get("ccw.document.archived.updates").counter().count());
            assertEquals(2, DocumentMetricsTest.count(registry, "archive", "failure"));
            assertEquals(1, DocumentMetricsTest.count(registry, "archive", "success"));
        } finally { ReflectionTestUtils.invokeMethod(archive, "stop"); }
    }

    double gauge(String name) { return registry.get(name).gauge().value(); }
    double recovery(String status) { return registry.get("ccw.document.store.recovery.tasks").tag("status", status).gauge().value(); }
}
