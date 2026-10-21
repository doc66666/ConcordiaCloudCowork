package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.config.DocumentArchiveConfig;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateLogService;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentArchiveServiceImpl;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Real PostgreSQL commit boundary, using the content integration fixture's dedicated PG endpoint.
 * Run alone against a fresh test cluster with COLLAB_CONTENT_IT=true. Only the log/Redis boundary
 * is mocked; the archive mapper, SQL, transaction manager and independent durability reads are real.
 * Persistent rows are random-scope isolated; the deferred fault uses a transaction-local temp table.
 */
@EnabledIfEnvironmentVariable(named = "COLLAB_CONTENT_IT", matches = "true")
class DocumentArchiveTransactionPostgresTest {
    private static final long DOCUMENT_ID = 10;
    private final String scope = "tx-it-" + UUID.randomUUID().toString().substring(0, 16);
    private final List<ServerUpdateDto> updates = List.of(update(1), update(2));
    private HikariDataSource ds;
    private JdbcTemplate jdbc;
    private DocumentArchiveMapper mapper;
    private DocumentUpdateLogService logs;
    private DocumentArchiveServiceImpl archive;
    private SimpleMeterRegistry registry;

    @BeforeEach void setup() {
        var config = new DocumentArchiveConfig();
        ds = config.documentArchiveDataSource(
                "jdbc:postgresql://localhost:15433/collaboration?socketTimeout=15", "collab_app", "123456");
        jdbc = config.documentArchiveJdbc(ds);
        mapper = new DocumentArchiveMapper(jdbc, scope);
        mapper.create(DOCUMENT_ID);
        logs = mock(DocumentUpdateLogService.class);
        when(logs.head(DOCUMENT_ID)).thenReturn(2L);
        when(logs.readForArchive(eq(DOCUMENT_ID), anyLong(), eq(32), eq(1024 * 1024)))
                .thenAnswer(call -> updates.stream()
                        .filter(update -> update.getServerSeq() > (long) call.getArgument(1)).toList());
        registry = new SimpleMeterRegistry();
        archive = new DocumentArchiveServiceImpl(mapper, logs, config.documentArchiveTransactions(ds), 1000);
        archive.setMetrics(new DocumentMetrics(registry));
    }

    @AfterEach void cleanup() {
        try {
            if (archive != null) ReflectionTestUtils.invokeMethod(archive, "stop");
            if (jdbc != null) {
                jdbc.update("DELETE FROM collaboration.document_update WHERE scope=?", scope);
                jdbc.update("DELETE FROM collaboration.document_state WHERE scope=?", scope);
            }
        } finally {
            if (registry != null) registry.close();
            if (ds != null) ds.close();
        }
    }

    @Test void deferredPostgresCommitFailureRollsBackRowsAndWatermarkWithoutCountingOrPublishing()
            throws SQLException {
        var callbackCompleted = new AtomicBoolean();
        when(logs.readForArchive(DOCUMENT_ID, 0, 32, 1024 * 1024)).thenAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            // Both INSERTs succeed. PostgreSQL, not a mocked transaction manager, rejects COMMIT.
            // Rolling back also removes this table, with no persistent DDL or shared-schema fault.
            jdbc.execute("""
                    CREATE TEMP TABLE ccw_archive_commit_failure (
                        value integer,
                        CONSTRAINT ccw_archive_commit_failure_unique UNIQUE (value)
                            DEFERRABLE INITIALLY DEFERRED
                    ) ON COMMIT DROP
                    """);
            jdbc.update("INSERT INTO ccw_archive_commit_failure(value) VALUES (1), (1)");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) {
                    assertEquals(2L, jdbc.queryForObject(
                            "SELECT count(*) FROM collaboration.document_update WHERE scope=? AND document_id=?",
                            Long.class, scope, DOCUMENT_ID));
                    assertEquals(2, mapper.metadata(DOCUMENT_ID, false, false).getDurableSeq());
                    // The archive callback finished its writes, but another connection sees neither.
                    assertDoesNotThrow(() -> assertPersistedState(0, 0));
                    assertEquals(0, archivedUpdates());
                    verify(logs, never()).markArchived(anyLong(), anyLong());
                    callbackCompleted.set(true);
                }
            });
            return updates;
        });

        var failure = assertThrows(TransactionSystemException.class, () -> archive.archiveOnce(DOCUMENT_ID));
        assertTrue(callbackCompleted.get(), "The failure must occur after the SQL callback completed");
        var sqlFailure = assertInstanceOf(SQLException.class, failure.getCause());
        assertEquals("23505", sqlFailure.getSQLState(), "Expected PostgreSQL's deferred unique violation");
        assertTrue(sqlFailure.getMessage().contains("ccw_archive_commit_failure_unique"));
        assertPersistedState(0, 0);
        assertEquals(0, archivedUpdates());
        assertEquals(1, stage("archive_read", "success"));
        assertEquals(1, stage("archive_transaction", "failure"));
        assertEquals(1, stage("archive_commit", "failure"));
        assertEquals(0, stage("archive_commit", "success"));
        assertEquals(0, stage("watermark_publish_transaction", "success"));
        assertEquals(0, stage("watermark_publish_transaction", "failure"));
        verify(logs, never()).markArchived(anyLong(), anyLong());
    }

    @Test void publishFailurePreservesActuallyCommittedRowsWatermarkAndCountAndRetryDoesNotDoubleCount()
            throws SQLException {
        var publishedWatermark = new AtomicLong();
        var publishFailure = new IllegalStateException("Injected Redis watermark publication failure");
        doAnswer(call -> {
            // This runs inside the second transaction, so a separate connection proves that the
            // first transaction really committed before the publish attempt, not merely afterwards.
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertPersistedState(2, 2);
            assertEquals(2, archivedUpdates());
            throw publishFailure;
        }).when(logs).markArchived(DOCUMENT_ID, 2);

        assertSame(publishFailure, assertThrows(IllegalStateException.class, () -> archive.archiveOnce(DOCUMENT_ID)));
        assertPersistedState(2, 2);
        assertEquals(0, publishedWatermark.get());
        assertEquals(2, archivedUpdates());
        assertEquals(1, stage("archive_transaction", "success"));
        assertEquals(1, stage("archive_commit", "success"));
        assertEquals(0, stage("archive_commit", "failure"));
        assertEquals(1, stage("watermark_publish_transaction", "failure"));
        verify(logs).markArchived(DOCUMENT_ID, 2);

        doAnswer(call -> {
            assertPersistedState(2, 2);
            publishedWatermark.set(call.getArgument(1));
            return null;
        }).when(logs).markArchived(DOCUMENT_ID, 2);
        archive.archiveOnce(DOCUMENT_ID);
        assertPersistedState(2, 2);
        assertEquals(2, publishedWatermark.get());
        assertEquals(2, archivedUpdates(), "Publishing the already committed batch must not count it twice");
        assertEquals(2, stage("archive_commit", "success"));
        assertEquals(1, stage("watermark_publish_transaction", "success"));
        assertEquals(1, stage("watermark_publish_transaction", "failure"));
        verify(logs, times(2)).markArchived(DOCUMENT_ID, 2);
        verify(logs).readForArchive(DOCUMENT_ID, 2, 32, 1024 * 1024);
    }

    /** Deliberately bypass JdbcTemplate's thread-bound connection even when called in a transaction. */
    private void assertPersistedState(int expectedCount, long expectedWatermark) throws SQLException {
        try (var connection = ds.getConnection()) {
            try (var state = connection.prepareStatement("""
                    SELECT archived_seq, snapshot_seq FROM collaboration.document_state
                    WHERE scope=? AND document_id=?
                    """)) {
                state.setQueryTimeout(5);
                state.setString(1, scope); state.setLong(2, DOCUMENT_ID);
                try (var rows = state.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(expectedWatermark, rows.getLong("archived_seq"));
                    assertEquals(0, rows.getLong("snapshot_seq"));
                    assertFalse(rows.next());
                }
            }
            try (var statement = connection.prepareStatement("""
                    SELECT server_seq, client_instance_id, client_seq, payload
                    FROM collaboration.document_update WHERE scope=? AND document_id=? ORDER BY server_seq
                    """)) {
                statement.setQueryTimeout(5);
                statement.setString(1, scope); statement.setLong(2, DOCUMENT_ID);
                try (var rows = statement.executeQuery()) {
                    for (int i = 0; i < expectedCount; i++) {
                        assertTrue(rows.next(), "Missing persisted update " + (i + 1));
                        var expected = updates.get(i);
                        assertEquals(expected.getServerSeq(), rows.getLong("server_seq"));
                        assertEquals(expected.getClientInstanceId(), rows.getString("client_instance_id"));
                        assertEquals(expected.getClientSeq(), rows.getLong("client_seq"));
                        assertArrayEquals(expected.getPayload(), rows.getBytes("payload"));
                    }
                    assertFalse(rows.next(), "Unexpected extra persisted update");
                }
            }
        }
    }

    private static ServerUpdateDto update(long sequence) {
        var update = new ServerUpdateDto();
        update.setDocumentId(DOCUMENT_ID); update.setServerSeq(sequence); update.setClientSeq(sequence);
        update.setClientInstanceId("123e4567-e89b-12d3-a456-426614174000");
        update.setPayload(DocumentContentClusterTest.ALPHA.clone());
        return update;
    }

    private double archivedUpdates() { return registry.get("ccw.document.archived.updates").counter().count(); }
    private long stage(String name, String outcome) {
        return registry.get("ccw.document.stage").tags("stage", name, "outcome", outcome).timer().count();
    }
}
