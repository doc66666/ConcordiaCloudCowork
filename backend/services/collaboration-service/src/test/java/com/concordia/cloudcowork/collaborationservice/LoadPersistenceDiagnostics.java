package com.concordia.cloudcowork.collaborationservice;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Test-only, bounded, SELECT-only evidence. Never upgrades a load outcome or forces an archive/snapshot. */
final class LoadPersistenceDiagnostics {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @FunctionalInterface interface ConnectionSource { Connection open() throws SQLException; }

    static ConnectionSource source(String url, String user, String password) {
        // Hikari fixture URL contains socketTimeout=15; URL values override Properties in pgjdbc.
        // Drop query parameters here and supply all diagnostic limits explicitly.
        String baseUrl = url.split("\\?", 2)[0];
        return () -> {
            var p = new Properties();
            p.setProperty("user", user); p.setProperty("password", password);
            p.setProperty("connectTimeout", "1"); p.setProperty("loginTimeout", "1");
            p.setProperty("socketTimeout", "1"); p.setProperty("cancelSignalTimeout", "1");
            p.setProperty("ApplicationName", "load-persistence-diagnostics");
            p.setProperty("options", "-c default_transaction_read_only=on -c statement_timeout=750 -c lock_timeout=500");
            return DriverManager.getConnection(baseUrl, p);
        };
    }

    static void capture(Path directory, String scope, Collection<Long> ids, ConnectionSource source,
                        int seconds, boolean writersStopped) throws java.io.IOException {
        long start = System.nanoTime(), deadline = start + TimeUnit.SECONDS.toNanos(seconds);
        var evidence = new LinkedHashMap<String, Object>();
        var documents = new ArrayList<Map<String, Object>>();
        evidence.put("status", "STARTED"); evidence.put("scope", scope);
        evidence.put("startedAt", Instant.now().toString()); evidence.put("budgetSeconds", seconds);
        evidence.put("loadCoordinatorStopped", writersStopped); evidence.put("documents", documents);
        evidence.put("limitations", List.of("Diagnostic only; does not change load or durability verdict",
                "One SELECT snapshot per document; archive may advance between documents",
                "No payload/text validation and no forced archive or snapshot; descendant exit needs outer lifecycle evidence",
                "Missing report/receipt evidence is UNKNOWN, not zero accepted updates"));
        write(directory, evidence); // Even connect/query failure leaves a non-empty artifact.
        try {
            if (seconds < 0 || seconds > 15) throw new IllegalArgumentException("Diagnostic budget must be 0..15 seconds");
            if (!scope.matches("it-[a-z0-9-]{1,29}") || ids.size() > 256 || ids.stream().anyMatch(id -> id == null || id < 1))
                throw new IllegalArgumentException("Diagnostics require bounded isolated fixture IDs");
            JsonNode report = null;
            Path reportPath = directory.resolve("report.json");
            if (Files.exists(reportPath) && Files.size(reportPath) <= 8 * 1024 * 1024) {
                try { report = JSON.readTree(Files.readString(reportPath)); }
                catch (RuntimeException badReport) { evidence.put("reportReadError", badReport.getClass().getSimpleName()); }
            }
            var outcomes = new ArrayList<Map<String, Object>>();
            var expected = new HashMap<Long, Long>();
            if (report != null) for (var run : report.path("cases")) {
                var outcome = new LinkedHashMap<String, Object>();
                outcome.put("case", run.path("name").asText()); outcome.put("loadStatus", run.path("status").asText());
                // Global receipt counts are not incorrectly assigned to each document.
                for (String field : List.of("totalAcceptedIncludingWarmup", "sentUpdates", "receipts", "countsComplete"))
                    if (run.has(field)) outcome.put(field, run.get(field));
                outcomes.add(outcome);
                for (var document : run.path("documentChecks"))
                    if (document.path("id").isIntegralNumber() && document.path("updates").isIntegralNumber()
                            && document.path("updates").asLong() >= 0)
                        expected.put(document.path("id").asLong(), document.path("updates").asLong());
            }
            evidence.put("loadCases", outcomes);
            evidence.put("receiptEvidence", outcomes.isEmpty() ? "UNKNOWN" : "SEE_LOAD_CASES");
            if (seconds == 0 || source == null || Thread.currentThread().isInterrupted()) {
                evidence.put("status", "SKIPPED");
                evidence.put("reason", seconds == 0 ? "DISABLED" : source == null ? "FIXTURE_NOT_READY" : "INTERRUPTED");
                return;
            }
            if (System.nanoTime() >= deadline) { evidence.put("status", "BUDGET_EXHAUSTED"); return; }
            try (var connection = source.open()) {
                connection.setReadOnly(true);
                for (long id : new TreeSet<>(ids)) {
                    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
                        evidence.put("status", "BUDGET_EXHAUSTED"); return;
                    }
                    connection.setNetworkTimeout(Runnable::run, (int) Math.min(1000, Math.max(1, remaining)));
                    // Both watermarks and counts share one statement snapshot. No bytea is fetched.
                    String sql = """
                        SELECT s.snapshot_seq,s.archived_seq,s.deleted,s.recovery_id,
                               count(u.server_seq) AS stored_count,min(u.server_seq) AS min_seq,max(u.server_seq) AS max_seq,
                               count(u.server_seq) FILTER (WHERE u.server_seq BETWEEN 1 AND s.archived_seq) AS through_archived
                        FROM collaboration.document_state s LEFT JOIN collaboration.document_update u
                          ON u.scope=s.scope AND u.document_id=s.document_id
                        WHERE s.scope=? AND s.document_id=?
                        GROUP BY s.snapshot_seq,s.archived_seq,s.deleted,s.recovery_id
                        """;
                    var row = new LinkedHashMap<String, Object>(); row.put("documentId", id);
                    documents.add(row);
                    try (var statement = connection.prepareStatement(sql)) {
                        statement.setQueryTimeout(1); statement.setString(1, scope); statement.setLong(2, id);
                        try (var rs = statement.executeQuery()) {
                            if (!rs.next()) { row.put("status", "STATE_MISSING"); continue; }
                            long archived = rs.getLong("archived_seq"), snapshot = rs.getLong("snapshot_seq");
                            long stored = rs.getLong("stored_count"), through = rs.getLong("through_archived");
                            row.put("snapshotSeq", snapshot); row.put("archivedSeq", archived);
                            row.put("storedUpdates", stored); row.put("minSeq", rs.getObject("min_seq"));
                            row.put("maxSeq", rs.getObject("max_seq")); row.put("deleted", rs.getBoolean("deleted"));
                            row.put("recoveryId", rs.getString("recovery_id"));
                            row.putAll(assess(snapshot, archived, stored, through, expected.get(id)));
                        }
                    } catch (SQLException error) {
                        row.put("status", "QUERY_FAILED"); row.put("sqlState", error.getSQLState());
                        throw error; // No repeated retries against an unhealthy dependency.
                    }
                }
            }
            evidence.put("status", System.nanoTime() > deadline ? "BUDGET_EXHAUSTED" : "OBSERVED");
        } catch (Exception error) {
            evidence.put("status", "UNAVAILABLE"); evidence.put("errorType", error.getClass().getSimpleName());
            if (error instanceof SQLException sql) evidence.put("sqlState", sql.getSQLState());
        } finally {
            evidence.put("finishedAt", Instant.now().toString());
            evidence.put("elapsedSeconds", (System.nanoTime() - start) / 1e9);
            write(directory, evidence);
        }
    }

    static Map<String, Object> assess(long snapshot, long archived, long stored, long through, Long expected) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", snapshot < 0 || snapshot > archived || through != archived || stored != archived
                ? "STRUCTURAL_MISMATCH" : "STRUCTURALLY_CONSISTENT");
        result.put("missingThroughArchived", Math.max(0, archived - through));
        result.put("rowsBeyondArchived", stored - through);
        result.put("snapshotLag", Math.max(0, archived - snapshot));
        result.put("expectedUpdates", expected);
        result.put("clientCountComparison", expected == null ? "UNKNOWN" : expected == archived ? "MATCH" : "MISMATCH");
        result.put("clientCountShortfall", expected == null ? null : Math.max(0, expected - through));
        return result;
    }

    private static void write(Path directory, Map<String, Object> evidence) throws java.io.IOException {
        Path temporary = directory.resolve("persistence-diagnostics.json.tmp");
        Path destination = directory.resolve("persistence-diagnostics.json");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
        try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING); }
    }
}
