package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real, opt-in PostgreSQL fault fixtures, not a load/capacity or document-text acceptance test.
 * Requires a fresh, exclusively owned local PG database with no collaboration schema. The supervisor
 * must set COLLAB_DIAGNOSTIC_PG_TOKEN and COMMENT ON DATABASE collaboration to
 * 'diagnostic-revalidation:<same token>'. No application, Redis, codec, mock JDBC, or SQL rewriting.
 * Evidence survives the test in target/diagnostic-revalidation/<random it-scope>/.
 */
@EnabledIfEnvironmentVariable(named = "COLLAB_DIAGNOSTIC_PG_IT", matches = "true")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class LoadPersistenceDiagnosticsPostgresTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String URL = "jdbc:postgresql://localhost:15433/collaboration";
    private static final String USER = "collab_app", PASSWORD = "123456"; // Existing disposable local fixture only.
    private static final int DIAGNOSTIC_SECONDS = 3;
    private final String scope = "it-diag-" + UUID.randomUUID().toString().substring(0, 20);
    private final Path directory = Path.of("target", "diagnostic-revalidation", scope).toAbsolutePath();
    private final Map<String, Object> evidence = new LinkedHashMap<>();
    private Connection fixture;
    private boolean ownsSchema;
    private Map<String, String> before;

    @RegisterExtension
    final TestWatcher outcome = new TestWatcher() {
        @Override public void testSuccessful(ExtensionContext context) { outcome("PASSED", null); }
        @Override public void testFailed(ExtensionContext context, Throwable error) { outcome("FAILED", error); }
        @Override public void testAborted(ExtensionContext context, Throwable error) { outcome("ABORTED", error); }
        private void outcome(String status, Throwable error) {
            try {
                var result = new LinkedHashMap<String, Object>();
                result.put("status", status); result.put("scope", scope); result.put("at", Instant.now().toString());
                if (error != null) result.put("failureType", error.getClass().getName());
                write("test-outcome.json", result);
            } catch (Exception errorWritingEvidence) {
                throw new IllegalStateException("Cannot persist diagnostic fixture outcome", errorWritingEvidence);
            }
        }
    };

    @BeforeEach void setup(TestInfo info) throws Exception {
        Files.createDirectories(directory);
        evidence.put("case", info.getTestMethod().orElseThrow().getName());
        evidence.put("scope", scope); evidence.put("startedAt", Instant.now().toString());
        evidence.put("purpose", "Artificial small PostgreSQL diagnostic fixture; not capacity or text validation");
        evidence.put("sqlRewritten", false);
        write("fixture-evidence.json", evidence);

        String token = System.getenv("COLLAB_DIAGNOSTIC_PG_TOKEN");
        assertNotNull(token, "Supervisor must identify its exclusively owned disposable PG database");
        assertTrue(token.matches("it-[a-z0-9-]{1,29}"), "Invalid disposable PG ownership token");
        fixture = fixtureConnection();
        try (var statement = fixture.createStatement(); var rows = statement.executeQuery("""
                SELECT current_database(), current_user, version(),
                       shobj_description(oid, 'pg_database') AS ownership
                FROM pg_database WHERE datname=current_database()
                """)) {
            assertTrue(rows.next());
            assertEquals("collaboration", rows.getString(1)); assertEquals(USER, rows.getString(2));
            assertEquals("diagnostic-revalidation:" + token, rows.getString("ownership"),
                    "Refusing DDL: database is not this phase's exclusively owned disposable fixture");
            evidence.put("postgresVersion", rows.getString(3));
            evidence.put("ownershipVerified", true); evidence.put("ownerToken", token);
        }
        assertFalse(schemaExists(), "Refusing to use or clean an existing collaboration schema");
        // CREATE without IF NOT EXISTS is the ownership claim. Never drop a pre-existing schema.
        execute("CREATE SCHEMA collaboration");
        ownsSchema = true;
        ScriptUtils.executeSqlScript(fixture, new ClassPathResource("db/document-store.sql"));
        seed(10, 2, 5, false, "0");
        seed(20, 0, 2, true, "fixture-recovery");
        before = fingerprints();
        evidence.put("before", before);
        evidence.put("knownRows", Map.of("documents", 2, "updates", 7, "recoveries", 0));
        write("fixture-evidence.json", evidence);
    }

    @AfterEach void cleanup() throws Exception {
        Throwable failure = null;
        var cleanup = new LinkedHashMap<String, Object>();
        cleanup.put("scope", scope); cleanup.put("ownedSchema", ownsSchema);
        if (ownsSchema) {
            try {
                var after = fingerprints();
                evidence.put("after", after);
                evidence.put("databaseRowsUnchanged", Objects.equals(before, after));
                assertEquals(before, after, "Diagnostic capture must not change any fixture row, including xmin");
            } catch (Exception | AssertionError error) { failure = error; }
            try {
                execute("DROP SCHEMA collaboration CASCADE");
                assertFalse(schemaExists(), "Owned fixture schema was not removed");
                cleanup.put("schemaRemoved", true);
            } catch (Exception | AssertionError error) {
                cleanup.put("schemaRemoved", false);
                if (failure == null) failure = error; else failure.addSuppressed(error);
            }
        }
        try {
            if (fixture != null) fixture.close();
            cleanup.put("fixtureConnectionClosed", fixture == null || fixture.isClosed());
        } catch (SQLException error) {
            if (failure == null) failure = error; else failure.addSuppressed(error);
        }
        cleanup.put("completed", failure == null); cleanup.put("at", Instant.now().toString());
        write("fixture-evidence.json", evidence); write("cleanup.json", cleanup);
        System.out.println("PostgreSQL diagnostic fixture evidence: " + directory);
        if (failure instanceof Exception error) throw error;
        if (failure instanceof AssertionError error) throw error;
    }

    @Test void knownWatermarksAndPerDocumentCountsAreObservedWithoutMutation() throws Exception {
        writeReport("PASSED", 5);
        var result = capture(List.of(10L, 20L), diagnosticSource());
        assertEquals("OBSERVED", result.path("status").asText());
        assertEquals("SEE_LOAD_CASES", result.path("receiptEvidence").asText());
        assertTrue(result.path("loadCoordinatorStopped").asBoolean());
        assertEquals(2, result.path("documents").size());
        var first = result.path("documents").get(0);
        var second = result.path("documents").get(1);
        assertEquals(10, first.path("documentId").asLong());
        assertEquals(2, first.path("snapshotSeq").asLong()); assertEquals(5, first.path("archivedSeq").asLong());
        assertEquals(5, first.path("storedUpdates").asLong()); assertEquals(1, first.path("minSeq").asLong());
        assertEquals(5, first.path("maxSeq").asLong()); assertEquals(3, first.path("snapshotLag").asLong());
        assertEquals(0, first.path("missingThroughArchived").asLong());
        assertEquals(0, first.path("rowsBeyondArchived").asLong());
        assertEquals("STRUCTURALLY_CONSISTENT", first.path("status").asText());
        assertEquals("MATCH", first.path("clientCountComparison").asText());
        assertEquals(5, first.path("expectedUpdates").asLong());
        assertFalse(first.path("deleted").asBoolean()); assertEquals("0", first.path("recoveryId").asText());
        assertEquals(20, second.path("documentId").asLong());
        assertEquals(2, second.path("expectedUpdates").asLong(), "Global seven receipts must not be assigned to every document");
        assertEquals("MATCH", second.path("clientCountComparison").asText());
        assertTrue(second.path("deleted").asBoolean()); assertEquals("fixture-recovery", second.path("recoveryId").asText());
    }

    @Test void missingReportMeansUnknownClientCountNotZero() throws Exception {
        assertFalse(Files.exists(directory.resolve("report.json")));
        assertUnknownReport(capture(List.of(10L), diagnosticSource()));
    }

    @Test void malformedReportIsPreservedAndMeansUnknownClientCount() throws Exception {
        Files.writeString(directory.resolve("report.json"), "{not-json");
        var result = capture(List.of(10L), diagnosticSource());
        assertUnknownReport(result); assertTrue(result.has("reportReadError"));
        assertEquals("{not-json", Files.readString(directory.resolve("report.json")));
    }

    @Test void failedSyntheticLoadVerdictIsNotUpgradedByObservedPostgres() throws Exception {
        assertFailedReportPreserved("FAILED");
    }

    @Test void invalidSyntheticLoadVerdictIsNotUpgradedByObservedPostgres() throws Exception {
        assertFailedReportPreserved("OVERLOADED_OR_INVALID");
    }

    @Test void realAccessExclusiveLockFailsAtConfiguredLockTimeoutWithoutRetry() throws Exception {
        try (var blocker = fixtureConnection()) {
            blocker.setAutoCommit(false);
            try {
                try (var statement = blocker.createStatement()) {
                    statement.execute("LOCK TABLE collaboration.document_update IN ACCESS EXCLUSIVE MODE");
                    try (var rows = statement.executeQuery("""
                            SELECT count(*) FROM pg_locks WHERE pid=pg_backend_pid()
                            AND relation='collaboration.document_update'::regclass
                            AND mode='AccessExclusiveLock' AND granted
                            """)) {
                        assertTrue(rows.next()); assertEquals(1, rows.getLong(1));
                        evidence.put("ownAccessExclusiveLockVerified", true);
                    }
                }
                assertQueryFailure(capture(List.of(10L, 20L), diagnosticSource()), "55P03");
            } finally {
                blocker.rollback();
                evidence.put("blockingTransactionRolledBack", true);
            }
        }
        assertEquals("OBSERVED", captureRecovery("after-lock-release").path("status").asText());
    }

    @Test void realSlowViewFailsAtConfiguredStatementTimeoutWithoutRetry() throws Exception {
        // Only this freshly created, exclusively owned schema is changed. pg_sleep is an artificial
        // SQL execution delay, not a performance workload. Diagnostics' source and SELECT stay exact.
        try (var restore = slowStateView()) {
            evidence.put("artificialDelay", "Owned document_state view CROSS JOIN pg_sleep(2)");
            assertQueryFailure(capture(List.of(10L, 20L), diagnosticSource()), "57014");
        }
        evidence.put("originalTableRestored", true);
        assertEquals("OBSERVED", captureRecovery("after-view-restoration").path("status").asText());
    }

    @Test void unavailableLoopbackPostgresLeavesExplicitUnavailableEvidence() throws Exception {
        int port;
        // Reserve then close a loopback port, without stopping or changing the actual PG dependency.
        try (var reservation = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = reservation.getLocalPort();
        }
        evidence.put("closedLoopbackPort", port);
        var unavailable = LoadPersistenceDiagnostics.source(
                "jdbc:postgresql://127.0.0.1:" + port + "/collaboration", USER, PASSWORD);
        var result = capture(List.of(10L, 20L), unavailable);
        assertEquals("UNAVAILABLE", result.path("status").asText());
        assertEquals("08001", result.path("sqlState").asText());
        assertEquals("UNKNOWN", result.path("receiptEvidence").asText());
        assertEquals(0, result.path("documents").size()); assertTrue(result.has("errorType"));
        assertFalse(Files.readString(directory.resolve("persistence-diagnostics.json")).contains(PASSWORD));
    }

    @Test void actualSourceEnforcesReadOnlyAndOverridesLongUrlTimeouts() throws Exception {
        try (var connection = diagnosticSource().open(); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("""
                    SELECT current_setting('default_transaction_read_only'),
                           current_setting('statement_timeout'), current_setting('lock_timeout')
                    """)) {
                assertTrue(rows.next()); assertEquals("on", rows.getString(1));
                assertEquals("750ms", rows.getString(2)); assertEquals("500ms", rows.getString(3));
                evidence.put("serverSettings", Map.of("default_transaction_read_only", rows.getString(1),
                        "statement_timeout", rows.getString(2), "lock_timeout", rows.getString(3)));
            }
            assertEquals(1000, connection.getNetworkTimeout());
            SQLException denial = assertThrows(SQLException.class, () -> {
                try (var insert = connection.prepareStatement(
                        "INSERT INTO collaboration.document_state(scope,document_id) VALUES (?,999)")) {
                    insert.setString(1, scope); insert.executeUpdate();
                }
            });
            assertEquals("25006", denial.getSQLState());
            evidence.put("attemptedFixtureInsertRejectedSqlState", denial.getSQLState());
        }
        assertEquals("OBSERVED", capture(List.of(10L), diagnosticSource()).path("status").asText());
    }

    private JsonNode capture(List<Long> ids, LoadPersistenceDiagnostics.ConnectionSource source) throws Exception {
        long started = System.nanoTime();
        assertTimeout(Duration.ofSeconds(5), () ->
                LoadPersistenceDiagnostics.capture(directory, scope, ids, source, DIAGNOSTIC_SECONDS, true));
        evidence.put("captureWallSeconds", (System.nanoTime() - started) / 1e9);
        var result = JSON.readTree(Files.readString(directory.resolve("persistence-diagnostics.json")));
        assertEquals(scope, result.path("scope").asText());
        assertEquals(DIAGNOSTIC_SECONDS, result.path("budgetSeconds").asInt());
        assertTrue(result.path("elapsedSeconds").asDouble() < 5);
        assertFalse(result.path("finishedAt").asText().isBlank());
        assertFalse(Files.exists(directory.resolve("persistence-diagnostics.json.tmp")));
        return result;
    }

    private JsonNode captureRecovery(String name) throws Exception {
        Path recovery = Files.createDirectories(directory.resolve(name));
        assertTimeout(Duration.ofSeconds(5), () -> LoadPersistenceDiagnostics.capture(
                recovery, scope, List.of(10L, 20L), diagnosticSource(), DIAGNOSTIC_SECONDS, true));
        return JSON.readTree(Files.readString(recovery.resolve("persistence-diagnostics.json")));
    }

    private void assertUnknownReport(JsonNode result) {
        assertEquals("OBSERVED", result.path("status").asText());
        assertEquals("UNKNOWN", result.path("receiptEvidence").asText());
        assertEquals(0, result.path("loadCases").size());
        var document = result.path("documents").get(0);
        assertEquals(5, document.path("archivedSeq").asLong());
        assertEquals("UNKNOWN", document.path("clientCountComparison").asText());
        assertTrue(document.path("expectedUpdates").isNull());
        assertTrue(document.path("clientCountShortfall").isNull());
    }

    private void assertFailedReportPreserved(String status) throws Exception {
        writeReport(status, 8);
        byte[] original = Files.readAllBytes(directory.resolve("report.json"));
        var result = capture(List.of(10L), diagnosticSource());
        assertEquals("OBSERVED", result.path("status").asText());
        assertEquals(status, result.path("loadCases").get(0).path("loadStatus").asText());
        var document = result.path("documents").get(0);
        assertEquals("STRUCTURALLY_CONSISTENT", document.path("status").asText());
        assertEquals("MISMATCH", document.path("clientCountComparison").asText());
        assertEquals(3, document.path("clientCountShortfall").asLong());
        assertArrayEquals(original, Files.readAllBytes(directory.resolve("report.json")));
        assertFalse(Files.exists(directory.resolve("durable-checks.json")), "Diagnostics cannot manufacture successful text acceptance");
    }

    private void assertQueryFailure(JsonNode result, String sqlState) {
        assertEquals("UNAVAILABLE", result.path("status").asText());
        assertEquals(sqlState, result.path("sqlState").asText());
        assertEquals(1, result.path("documents").size(), "Do not retry or query a second document after dependency failure");
        assertEquals("QUERY_FAILED", result.path("documents").get(0).path("status").asText());
        assertEquals(sqlState, result.path("documents").get(0).path("sqlState").asText());
    }

    private void writeReport(String status, long expectedFirst) throws Exception {
        write("report.json", Map.of("syntheticFixture", true, "cases", List.of(Map.of(
                "name", "synthetic-count-fixture", "status", status, "totalAcceptedIncludingWarmup", expectedFirst + 2,
                "sentUpdates", expectedFirst + 2, "receipts", expectedFirst + 2, "countsComplete", true,
                "documentChecks", List.of(Map.of("id", 10, "updates", expectedFirst), Map.of("id", 20, "updates", 2))))));
    }

    private LoadPersistenceDiagnostics.ConnectionSource diagnosticSource() {
        // Deliberately conflicting URL limits must be discarded by the actual diagnostic source().
        return LoadPersistenceDiagnostics.source(URL + "?socketTimeout=15&connectTimeout=15", USER, PASSWORD);
    }

    private Connection fixtureConnection() throws SQLException {
        var properties = new Properties();
        properties.setProperty("user", USER); properties.setProperty("password", PASSWORD);
        properties.setProperty("connectTimeout", "2"); properties.setProperty("loginTimeout", "2");
        properties.setProperty("socketTimeout", "3"); properties.setProperty("cancelSignalTimeout", "1");
        properties.setProperty("ApplicationName", "owned-diagnostic-fixture-" + scope);
        properties.setProperty("options", "-c statement_timeout=2000 -c lock_timeout=1000");
        return DriverManager.getConnection(URL, properties);
    }

    private void seed(long id, long snapshot, long archived, boolean deleted, String recoveryId) throws SQLException {
        try (var state = fixture.prepareStatement("""
                INSERT INTO collaboration.document_state(scope,document_id,snapshot_seq,archived_seq,deleted,recovery_id)
                VALUES (?,?,?,?,?,?)
                """)) {
            state.setString(1, scope); state.setLong(2, id); state.setLong(3, snapshot); state.setLong(4, archived);
            state.setBoolean(5, deleted); state.setString(6, recoveryId); state.executeUpdate();
        }
        UUID clientId = UUID.randomUUID();
        try (var update = fixture.prepareStatement("""
                INSERT INTO collaboration.document_update(scope,document_id,server_seq,client_instance_id,client_seq,payload)
                VALUES (?,?,?,?,?,?)
                """)) {
            for (long seq = 1; seq <= archived; seq++) {
                update.setString(1, scope); update.setLong(2, id); update.setLong(3, seq);
                update.setObject(4, clientId); update.setLong(5, seq); update.setBytes(6, new byte[]{0, 0});
                update.executeUpdate();
            }
        }
    }

    private AutoCloseable slowStateView() throws SQLException {
        execute("ALTER TABLE collaboration.document_state RENAME TO diagnostic_state_backing");
        try {
            execute("""
                    CREATE VIEW collaboration.document_state AS
                    SELECT s.* FROM collaboration.diagnostic_state_backing s CROSS JOIN pg_sleep(2)
                    """);
        } catch (SQLException error) {
            try { execute("ALTER TABLE collaboration.diagnostic_state_backing RENAME TO document_state"); }
            catch (SQLException restoreError) { error.addSuppressed(restoreError); }
            throw error;
        }
        return () -> {
            execute("DROP VIEW collaboration.document_state");
            execute("ALTER TABLE collaboration.diagnostic_state_backing RENAME TO document_state");
        };
    }

    private Map<String, String> fingerprints() throws Exception {
        var result = new LinkedHashMap<String, String>();
        for (String table : List.of("document_state", "document_update", "document_recovery")) {
            // Full row plus xmin catches even a no-op UPDATE. These are seven synthetic payloads only.
            String sql = "SELECT coalesce(jsonb_agg(row_data ORDER BY row_data::text)::text,'[]') FROM "
                    + "(SELECT to_jsonb(t) || jsonb_build_object('_xmin',t.xmin::text) AS row_data FROM collaboration."
                    + table + " t) rows";
            try (var statement = fixture.createStatement(); var rows = statement.executeQuery(sql)) {
                assertTrue(rows.next());
                result.put(table, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(rows.getString(1).getBytes(StandardCharsets.UTF_8))));
            }
        }
        return result;
    }

    private boolean schemaExists() throws SQLException {
        try (var statement = fixture.createStatement(); var rows = statement.executeQuery(
                "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='collaboration')")) {
            assertTrue(rows.next()); return rows.getBoolean(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (var statement = fixture.createStatement()) { statement.execute(sql); }
    }

    private void write(String filename, Object value) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(filename), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }
}
