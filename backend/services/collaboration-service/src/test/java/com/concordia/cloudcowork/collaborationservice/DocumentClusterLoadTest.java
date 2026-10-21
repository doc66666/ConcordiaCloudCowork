package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.concordia.cloudcowork.collaborationservice.DocumentContentClusterTest.JSON;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in only. Overload is preserved as evidence but cannot make the acceptance command pass. */
@EnabledIfEnvironmentVariable(named = "COLLAB_LOAD_TEST", matches = "true")
class DocumentClusterLoadTest {
    private final DocumentContentClusterTest fixture = new DocumentContentClusterTest();
    private final List<Process> children = new ArrayList<>();
    private final List<Process> applicationNodes = new ArrayList<>();
    private final Path directory = Path.of("target", "cluster-load", fixture.scope).toAbsolutePath();

    @Test void measureFixedArrivalAcrossIndependentNodes() throws Exception {
        assertFalse(Files.exists(Path.of("target","affinity-pause")), "Experiment paused between runs for driver calibration");
        Files.createDirectories(directory);
        String driver = System.getProperty("load.driver", "original");
        if (!Set.of("original", "sharded").contains(driver)) throw new IllegalArgumentException("load.driver must be original or sharded");
        boolean sharded = "sharded".equals(driver);
        int shards = Integer.getInteger("load.shards", 2);
        int workerHeapMiB = Integer.getInteger("load.worker-heap-mib", 256);
        if (sharded && (!Set.of(2, 4, 8, 16).contains(shards) || !Set.of(128, 256, 384).contains(workerHeapMiB)))
            throw new IllegalArgumentException("Sharded driver requires 2/4/8/16 shards and 128/256/384 MiB worker heaps");
        int nodes = Integer.getInteger("load.nodes", 2);
        if (nodes < 1 || nodes > 4) throw new IllegalArgumentException("load.nodes must be 1..4");
        int snapshotConvergenceSeconds = Integer.parseInt(System.getProperty("load.snapshot-convergence-seconds", "0"));
        if (snapshotConvergenceSeconds < 0 || snapshotConvergenceSeconds > 60)
            throw new IllegalArgumentException("load.snapshot-convergence-seconds must be 0..60");
        int diagnosticSeconds = Integer.parseInt(System.getProperty("load.diagnostic-seconds", "10"));
        if (diagnosticSeconds < 0 || diagnosticSeconds > 15)
            throw new IllegalArgumentException("load.diagnostic-seconds must be 0..15");
        List<Map<String, Object>> cases = List.of(
                plan("hot16-50", 16, 1, 50), plan("hot32-75", 32, 1, 75),
                plan("spread32-100", 32, 8, 100), plan("hot32-100", 32, 1, 100),
                plan("hot32-125", 32, 1, 125), plan("hot32-300", 32, 1, 300), plan("hot32-400", 32, 1, 400),
                plan("hot32-200", 32, 1, 200), plan("spread32-200", 32, 8, 200),
                plan("hot100-200", 100, 1, 200), plan("hot100-400", 100, 1, 400),
                plan("hot50-100", 50, 1, 100),plan("hot100-100",100,1,100),
                // Connection fan-out cases, NOT 500 concurrent writers at 500 updates/second.
                plan("hot250-25",250,1,25),plan("hot500-25",500,1,25),plan("hot500-35",500,1,35),
                plan("hot500-50",500,1,50),plan("hot500-100",500,1,100),
                plan("hot500-200",500,1,200),plan("hot500-500",500,1,500),
                plan("spread64-400", 64, 8, 400),
                // Fresh low-rate sessions on the same JVMs after overload; not an automatic reconnect test.
                plan("recovery16-50", 16, 1, 50));
        String selection = System.getProperty("load.cases", "");
        if (!selection.isBlank()) {
            var names = Set.of(selection.split(","));
            cases = cases.stream().filter(p -> names.contains(p.get("name"))).toList();
            assertEquals(names.size(), cases.size(), "Unknown load case name");
        }
        Process generator = null;
        Throwable primaryFailure = null;
        try {
            fixture.setup();
            for (int index = 0; index < cases.size(); index++)
                for (int d = 0; d < (int) cases.get(index).get("documents"); d++) fixture.documentIds.add(10L + index * 32L + d);
            var addresses = new ArrayList<JsonNode>();
            for (int i = 0; i < nodes; i++) addresses.add(startNode(i));
            String routing=System.getProperty("load.routing", "direct");
            JsonNode router="direct".equals(routing)?null:startRouter(addresses,routing);
            Path config = directory.resolve("config.json");
            var settings=new LinkedHashMap<String,Object>();
            settings.put("scope",fixture.scope); settings.put("output",directory.toString());
            settings.put("nodes",addresses); settings.put("cases",cases);settings.put("routing",routing);
            settings.put("wakeup",Boolean.getBoolean("load.wakeup"));
            settings.put("trace",Boolean.getBoolean("load.trace"));
            if (sharded) settings.put("sharding", Map.of("workers", shards, "workerHeapMiB", workerHeapMiB));
            if(router!=null) settings.put("router",router);
            Files.writeString(config, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(settings));
            var generatorArgs=new ArrayList<String>();generatorArgs.add(System.getProperty("benchmark.node","node"));
            generatorArgs.add(sharded ? "--max-old-space-size=256" :
                    (Boolean.getBoolean("cloud.conservative-jvm") ? "--max-old-space-size=256" : "--max-old-space-size=1024"));
            if(Boolean.getBoolean("load.profile")) {generatorArgs.add("--cpu-prof");generatorArgs.add("--cpu-prof-dir="+directory);}
            generatorArgs.add(sharded ? System.getProperty("load.sharded-script", "../yjs-codec/scripts/sharded/cluster-load-sharded.mjs")
                    : System.getProperty("load.original-script", "../yjs-codec/scripts/cluster-load.mjs"));
            generatorArgs.add(config.toString());
            generator = new ProcessBuilder(generatorArgs)
                    .redirectErrorStream(true).redirectOutput(directory.resolve("generator.log").toFile()).start();
            children.add(generator);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(
                    cases.size()*(Integer.getInteger("load.seconds",20)+Integer.getInteger("load.warmup-seconds",5)+180L)+120L);
            int sample = 0;
            while (!generator.waitFor(5, TimeUnit.SECONDS)) {
                assertTrue(System.nanoTime() < deadline, "Load generator timeout");
                // A read-only container sample, independent of the timed load-generator event loop.
                if (!Boolean.getBoolean("load.external-container-sampling")) {
                    var command=new ArrayList<String>();
                    if(System.getProperty("os.name").startsWith("Windows"))
                        command.addAll(List.of("wsl","-d","FedoraLinux-43","-u","root","--"));
                    command.addAll(List.of("docker","stats","--no-stream","--format","{{json .}}"));
                    String project=System.getProperty("load.compose-project","concordia-cloud-cowork-local");
                    command.addAll(List.of(project+"-document-redis-1",project+"-document-postgres-1",project+"-yjs-codec-1"));
                    Process stats = new ProcessBuilder(command).redirectErrorStream(true)
                            .redirectOutput(directory.resolve("containers-" + sample++ + ".jsonl").toFile()).start();
                    if (!stats.waitFor(5, TimeUnit.SECONDS)) stats.destroyForcibly();
                }
            }
            assertEquals(0, generator.exitValue(), "Inspect generator.log");
            JsonNode report = JSON.readTree(Files.readString(directory.resolve("report.json")));
            assertEquals(cases.size(), report.path("cases").size());
            if (sharded) {
                assertTrue(report.path("workerCleanup").path("completed").asBoolean(), "Sharded workers did not all exit");
                for (var run : report.path("cases")) if ("PASSED".equals(run.path("status").asText())) {
                    assertTrue(run.path("workerCleanup").path("completed").asBoolean());
                    assertTrue(run.path("driverValidity").path("passed").asBoolean());
                    assertEquals(shards, run.path("workerLifecycle").size());
                    for (var worker : run.path("workerLifecycle")) {
                        assertTrue(worker.path("exited").asBoolean());
                        assertEquals(0, worker.path("exitCode").asInt(-1));
                        assertTrue(worker.path("signal").isNull());
                    }
                }
            }
            if (snapshotConvergenceSeconds > 0) observeSnapshotConvergence(report, snapshotConvergenceSeconds);
            var durableChecks = new ArrayList<Map<String,Object>>();
            for (var run : report.path("cases")) {
                // A slow sharded generator can finish every client text check yet
                // fail driver validity. Still verify PG, without upgrading that
                // failed load; the original status assertion below remains.
                if (!hasCompleteClientEvidence(run)) continue;
                for (var document : run.has("documentChecks") ? run.path("documentChecks") : run.path("documents")) {
                    long id = document.path("id").asLong(), count = document.path("updates").asLong();
                    var snapshot = fixture.durableSnapshot(id);
                    assertNotNull(snapshot); assertEquals(count, snapshot.getServerSeq());
                    assertEquals(count, fixture.jdbc.queryForObject("SELECT count(*) FROM collaboration.document_update WHERE scope=? AND document_id=?", Long.class, fixture.scope, id));
                    var request = HttpRequest.newBuilder(URI.create("http://localhost:18090/materialize"))
                            .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                            .header("X-Codec-Token", "local-codec-development-token")
                            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                                    "snapshot", Base64.getEncoder().encodeToString(snapshot.getPayload()), "updates", List.of())))).build();
                    var response = fixture.http.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, response.statusCode());
                    assertEquals(document.path("text").asText(), JSON.readTree(response.body()).path("text").asText());
                    durableChecks.add(Map.of("case", run.path("name").asText(), "document", id, "updates", count, "verified", true));
                }
            }
            Files.writeString(directory.resolve("durable-checks.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(durableChecks));
            // A saturated load driver cannot establish backend capacity. Stop the matrix for diagnosis.
            for(var run:report.path("cases")) assertFalse(run.path("errors").has("GENERATOR_LATE"),
                    "Load generator saturated; preserve this run, recalibrate the driver before comparing backends");
            for (var run : report.path("cases")) assertEquals("PASSED", run.path("status").asText(),
                    "Invalid/failed load; inspect report and persistence-diagnostics, never count as capacity PASS");
        } catch (Exception | AssertionError failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
          try {
            // Stop the writer before observing; keep applications alive to observe natural archive progress.
            if (generator != null && generator.isAlive()) {
                generator.destroy();
                try {
                    if (!generator.waitFor(2, TimeUnit.SECONDS)) { generator.destroyForcibly(); generator.waitFor(2, TimeUnit.SECONDS); }
                } catch (InterruptedException interrupted) {
                    generator.destroyForcibly(); Thread.currentThread().interrupt();
                    // capture writes an explicit INTERRUPTED marker without opening a database connection.
                }
            }
            LoadPersistenceDiagnostics.capture(directory, fixture.scope, fixture.documentIds,
                    fixture.ds == null ? null : LoadPersistenceDiagnostics.source(
                            fixture.ds.getJdbcUrl(), fixture.ds.getUsername(), fixture.ds.getPassword()),
                    diagnosticSeconds, generator == null || !generator.isAlive());
          } catch (Exception diagnosticFailure) {
            if (primaryFailure != null) primaryFailure.addSuppressed(diagnosticFailure);
            else { primaryFailure = diagnosticFailure; throw diagnosticFailure; }
          } finally {
           try {
            for (var child : children) if (child.isAlive()) {
                child.getOutputStream().close();
                if (!child.waitFor(10, TimeUnit.SECONDS)) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); }
            }
            boolean stopped = children.stream().noneMatch(Process::isAlive);
            if (stopped) fixture.cleanup(); // Never clean while an owned child can still write.
            Files.writeString(directory.resolve("cleanup.json"), JSON.writeValueAsString(Map.of("completed", stopped, "at", Instant.now().toString())));
            assertTrue(stopped, "An owned child is still running; test data retained");
            System.out.println("Cluster load report: " + directory);
           } catch (Exception | AssertionError cleanupFailure) {
               if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure); else throw cleanupFailure;
           }
          }
        }
    }


    /** Full client evidence can justify PG verification, never a capacity PASS by itself. */
    static boolean hasCompleteClientEvidence(JsonNode run) {
        boolean eligible = "PASSED".equals(run.path("status").asText())
                || ("OVERLOADED_OR_INVALID".equals(run.path("status").asText())
                    && "PASSED".equals(run.path("clientValidationStatus").asText()));
        return eligible && run.path("clients").asInt(0) > 0
                && run.path("verifiedClientDocuments").asInt(-1) == run.path("clients").asInt()
                && run.path("documentChecks").isArray() && !run.path("documentChecks").isEmpty()
                && run.path("errors").isObject() && run.path("errors").isEmpty()
                && run.path("notSent").asInt(-1) == 0
                && run.path("unacknowledged").asInt(-1) == 0
                && run.path("unexpectedCloses").asInt(-1) == 0
                && run.path("sentUpdates").asLong(-1) > 0
                && run.path("sentUpdates").asLong(-1) == run.path("receipts").asLong(-2)
                && run.path("totalSentIncludingWarmup").asLong(-1)
                    == run.path("totalAcceptedIncludingWarmup").asLong(-2);
    }

    /** Optional read-only idle check, outside generator measurements and its delivery/archive drain. */
    private void observeSnapshotConvergence(JsonNode report, int seconds) throws Exception {
        long started = System.nanoTime(), deadline = started + TimeUnit.SECONDS.toNanos(seconds);
        var expected = new LinkedHashMap<Long, Long>();
        var generations = new HashMap<Long, String>();
        var observations = new ArrayList<Map<String, Object>>();
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("status", "RUNNING"); evidence.put("scope", fixture.scope);
        evidence.put("startedAt", Instant.now().toString()); evidence.put("maximumSeconds", seconds);
        evidence.put("loadReportFinishedAt", report.path("finishedAt").asText());
        evidence.put("expectedUpdatesIncludingWarmup", expected); evidence.put("observations", observations);
        evidence.put("nodePids", applicationNodes.stream().map(Process::pid).toList());
        evidence.put("method", "Read-only PostgreSQL metadata; no forced compaction or deadline reset");
        Throwable failure = null;
        try {
            for (var run : report.path("cases")) {
                assertEquals("PASSED", run.path("status").asText(), "Snapshot observation requires a passed load case");
                assertTrue(run.path("documentChecks").isArray() && !run.path("documentChecks").isEmpty(),
                        "Snapshot observation requires exact document checks");
                long total = 0;
                for (var document : run.path("documentChecks")) {
                    assertTrue(document.path("id").isIntegralNumber() && document.path("updates").isIntegralNumber(),
                            "Invalid document ID/update count in load report");
                    long id = document.path("id").asLong(), updates = document.path("updates").asLong();
                    assertTrue(id > 0 && updates > 0, "Snapshot target must be a populated test document");
                    assertNull(expected.put(id, updates), "Duplicate snapshot target");
                    total = Math.addExact(total, updates);
                }
                assertEquals(Math.multiplyExact(run.path("seconds").asLong() + run.path("warmupSeconds").asLong(),
                        run.path("rate").asLong()), total, "Snapshot targets must include all warmup and measured updates");
            }
            assertFalse(expected.isEmpty(), "No snapshot targets");
            assertEquals(report.path("nodes").size(), applicationNodes.size(), "Application node inventory mismatch");
            assertSnapshotNodesAlive();
            writeSnapshotEvidence(evidence);
            assertTrue(System.nanoTime() < deadline, "Snapshot observation deadline expired before connecting");
            // This is the fixture's existing loopback database, not a new service or shared connection-pool mutation.
            // Startup options are connection-local. SELECT only, no long transaction and no FOR UPDATE.
            var properties = new Properties();
            properties.setProperty("user", fixture.ds.getUsername());
            properties.setProperty("password", fixture.ds.getPassword());
            properties.setProperty("connectTimeout", "1"); properties.setProperty("loginTimeout", "1");
            properties.setProperty("socketTimeout", "1"); properties.setProperty("cancelSignalTimeout", "1");
            properties.setProperty("ApplicationName", "snapshot-convergence-observer");
            properties.setProperty("options", "-c default_transaction_read_only=on -c statement_timeout=750 -c lock_timeout=500");
            String placeholders = String.join(",", Collections.nCopies(expected.size(), "?"));
            String sql = "SELECT document_id,snapshot_seq,archived_seq,deleted,recovery_id,next_snapshot_at "
                    + "FROM collaboration.document_state WHERE scope=? AND document_id IN (" + placeholders + ") ORDER BY document_id";
            boolean converged = false;
            try (var connection = java.sql.DriverManager.getConnection(
                    "jdbc:postgresql://127.0.0.1:15433/collaboration", properties);
                 var statement = connection.prepareStatement(sql)) {
                statement.setString(1, fixture.scope);
                int parameter = 2;
                for (long id : expected.keySet()) statement.setLong(parameter++, id);
                while (!converged) {
                    assertSnapshotNodesAlive();
                    long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    assertTrue(remainingMillis > 0, "Stored snapshots did not converge within the observation budget");
                    connection.setNetworkTimeout(Runnable::run, (int) Math.min(1000, remainingMillis));
                    var rows = new ArrayList<Map<String, Object>>();
                    var observation = new LinkedHashMap<String, Object>();
                    observation.put("at", Instant.now().toString());
                    observation.put("elapsedSeconds", (System.nanoTime() - started) / 1e9);
                    observation.put("documents", rows); observations.add(observation);
                    try (var result = statement.executeQuery()) {
                        while (result.next()) {
                            var row = new LinkedHashMap<String, Object>();
                            row.put("documentId", result.getLong("document_id"));
                            row.put("snapshotSeq", result.getLong("snapshot_seq"));
                            row.put("archivedSeq", result.getLong("archived_seq"));
                            row.put("deleted", result.getBoolean("deleted"));
                            row.put("recoveryId", result.getString("recovery_id"));
                            row.put("nextSnapshotAt", result.getTimestamp("next_snapshot_at").toInstant().toString());
                            rows.add(row);
                        }
                    }
                    writeSnapshotEvidence(evidence); // Preserve completed samples even if a later assertion fails.
                    assertTrue(System.nanoTime() <= deadline, "Snapshot metadata arrived after the observation deadline");
                    assertSnapshotNodesAlive();
                    assertEquals(expected.size(), rows.size(), "Snapshot metadata missing for an expected document");
                    converged = true;
                    for (var row : rows) {
                        long id = (Long) row.get("documentId"), snapshot = (Long) row.get("snapshotSeq");
                        long archived = (Long) row.get("archivedSeq"), target = expected.get(id);
                        assertEquals(Boolean.FALSE, row.get("deleted"), "Snapshot target was deleted: " + id);
                        String generation = (String) row.get("recoveryId");
                        assertNotNull(generation, "Snapshot recovery ID missing: " + id);
                        generations.putIfAbsent(id, generation);
                        assertEquals(generations.get(id), generation, "Snapshot recovery generation changed: " + id);
                        assertTrue(snapshot >= 0 && snapshot <= archived && archived <= target,
                                "Invalid or unexpected snapshot/archive watermark: " + id);
                        converged &= snapshot == target && archived == target;
                    }
                    if (!converged) {
                        long remainingNanos = deadline - System.nanoTime();
                        assertTrue(remainingNanos > 0, "Stored snapshots did not converge within the observation budget");
                        TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.SECONDS.toNanos(1), remainingNanos));
                    }
                }
            }
            assertTrue(System.nanoTime() <= deadline, "Snapshot observation exceeded its deadline");
            assertSnapshotNodesAlive();
            evidence.put("status", "PASSED");
        } catch (Exception | AssertionError error) {
            failure = error;
            evidence.put("status", "FAILED");
            evidence.put("error", error.getClass().getSimpleName() + ": " + error.getMessage());
            throw error;
        } finally {
            evidence.put("finishedAt", Instant.now().toString());
            evidence.put("elapsedSeconds", (System.nanoTime() - started) / 1e9);
            try { writeSnapshotEvidence(evidence); }
            catch (Exception writeError) {
                if (failure != null) failure.addSuppressed(writeError); else throw writeError;
            }
        }
    }
    private void assertSnapshotNodesAlive() {
        assertFalse(applicationNodes.isEmpty(), "No application nodes retained for snapshot observation");
        for (var node : applicationNodes)
            assertTrue(node.isAlive(), "Application node exited during snapshot observation: " + node.pid());
    }
    private void writeSnapshotEvidence(Map<String, Object> evidence) throws java.io.IOException {
        Path destination = directory.resolve("snapshot-convergence.json");
        Path temporary = directory.resolve("snapshot-convergence.json.tmp");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private Map<String, Object> plan(String name, int clients, int documents, int rate) {
        return Map.of("name", name, "clients", clients, "documents", documents, "rate", rate,
                "mixed", Boolean.getBoolean("load.mixed"),
                "seconds", Integer.getInteger("load.seconds", 20), "warmupSeconds", Integer.getInteger("load.warmup-seconds", 5));
    }
    private JsonNode startNode(int index) throws Exception {
        Path ready = directory.resolve("node-" + index + "-ready.json"), args = directory.resolve("node-" + index + ".args");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, String.join(System.lineSeparator(), (Boolean.getBoolean("cloud.conservative-jvm") ? "-Xmx256m" : "-Xmx384m"),
                (System.getProperty("cloud.mockito-agent", "").isBlank() ? "" : "-javaagent:" + quote(System.getProperty("cloud.mockito-agent"))),
                (Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:MaxDirectMemorySize=64m" : "-XX:MaxDirectMemorySize=128m"),(Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:MaxMetaspaceSize=160m" : "-XX:MaxMetaspaceSize=192m"),(Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:ReservedCodeCacheSize=48m" : "-XX:ReservedCodeCacheSize=64m"),
                "-XX:+ExitOnOutOfMemoryError","-XX:ActiveProcessorCount="+Integer.getInteger("load.processors",4),
                "-Dload.wakeup="+Boolean.getBoolean("load.wakeup"),
                "-Dload.wakeup-coalesce-ms="+Long.getLong("load.wakeup-coalesce-ms",10),
                "-Dload.trace="+Boolean.getBoolean("load.trace"),
                "-Dload.write-queue="+Integer.getInteger("load.write-queue",64),
                "-Dload.codec-first-delay-ms="+Long.getLong("load.codec-first-delay-ms",0),
                "-Dload.archive-batch-size=" + Integer.getInteger("load.archive-batch-size", 32), "-cp", quote(classpath),
                ProcessCollaborationNode.class.getName(), fixture.scope, quote(ready.toString()), "load"));
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(), "@" + args)
                .redirectErrorStream(true).redirectOutput(directory.resolve("node-" + index + ".log").toFile()).start();
        children.add(process);
        applicationNodes.add(process);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.exists(ready) && process.isAlive() && System.nanoTime() < deadline) Thread.sleep(100);
        assertTrue(process.isAlive() && Files.exists(ready), "Node startup failed; inspect " + directory);
        return JSON.readTree(Files.readString(ready));
    }
    private static String quote(String value) { return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }
    private JsonNode startRouter(List<JsonNode> nodes, String routing) throws Exception {
        Path config=directory.resolve("router-config.json"),ready=directory.resolve("router-ready.json");
        Files.writeString(config,JSON.writeValueAsString(Map.of("scope",fixture.scope,"nodes",nodes,
                "routing",routing,"ready",ready.toString(),"tunnel",Boolean.getBoolean("load.tunnel"))));
        Process router=new ProcessBuilder(System.getProperty("benchmark.node","node"),"--max-old-space-size=128",
                System.getProperty("load.router-script", "../yjs-codec/scripts/experiment-router.mjs"),config.toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve("router.log").toFile()).start();
        children.add(router);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(!Files.exists(ready) && router.isAlive() && System.nanoTime()<deadline) Thread.sleep(50);
        assertTrue(router.isAlive() && Files.exists(ready),"Router startup failed");
        JsonNode readiness = JSON.readTree(Files.readString(ready));
        assertNotNull(readiness, "Router readiness must not be empty/null");
        assertTrue(readiness.isObject(), "Router readiness must be an object");
        assertEquals(routing, readiness.path("routing").asText(), "Router mode mismatch");
        assertEquals(router.pid(), readiness.path("pid").asLong(), "Router PID mismatch");
        assertTrue(readiness.path("port").canConvertToInt()
                && readiness.path("port").asInt() > 0 && readiness.path("port").asInt() <= 65535,
                "Router port missing/invalid");
        return readiness;
    }
}
