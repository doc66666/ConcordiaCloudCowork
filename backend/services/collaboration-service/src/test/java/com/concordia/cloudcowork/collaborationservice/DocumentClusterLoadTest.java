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

/** Explicit opt-in only. Expected overload is a measured result, not a correctness test failure. */
@EnabledIfEnvironmentVariable(named = "COLLAB_LOAD_TEST", matches = "true")
class DocumentClusterLoadTest {
    private final DocumentContentClusterTest fixture = new DocumentContentClusterTest();
    private final List<Process> children = new ArrayList<>();
    private final Path directory = Path.of("target", "cluster-load", fixture.scope).toAbsolutePath();

    @Test void measureFixedArrivalAcrossIndependentNodes() throws Exception {
        assertFalse(Files.exists(Path.of("target","affinity-pause")), "Experiment paused between runs for driver calibration");
        Files.createDirectories(directory);
        int nodes = Integer.getInteger("load.nodes", 2);
        if (nodes < 1 || nodes > 4) throw new IllegalArgumentException("load.nodes must be 1..4");
        List<Map<String, Object>> cases = List.of(
                plan("hot16-50", 16, 1, 50), plan("hot32-75", 32, 1, 75),
                plan("spread32-100", 32, 8, 100), plan("hot32-100", 32, 1, 100),
                plan("hot32-125", 32, 1, 125),
                plan("hot32-200", 32, 1, 200), plan("spread32-200", 32, 8, 200),
                plan("hot100-200", 100, 1, 200), plan("hot100-400", 100, 1, 400),
                plan("hot50-100", 50, 1, 100),plan("hot100-100",100,1,100),
                // Connection fan-out cases, NOT 500 concurrent writers at 500 updates/second.
                plan("hot250-25",250,1,25),plan("hot500-25",500,1,25),
                plan("spread64-400", 64, 8, 400),
                // Fresh low-rate sessions on the same JVMs after overload; not an automatic reconnect test.
                plan("recovery16-50", 16, 1, 50));
        String selection = System.getProperty("load.cases", "");
        if (!selection.isBlank()) {
            var names = Set.of(selection.split(","));
            cases = cases.stream().filter(p -> names.contains(p.get("name"))).toList();
            assertEquals(names.size(), cases.size(), "Unknown load case name");
        }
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
            if(router!=null) settings.put("router",router);
            Files.writeString(config, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(settings));
            var generatorArgs=new ArrayList<String>();generatorArgs.add(System.getProperty("benchmark.node","node"));
            generatorArgs.add(Boolean.getBoolean("cloud.conservative-jvm") ? "--max-old-space-size=256" : "--max-old-space-size=1024");
            if(Boolean.getBoolean("load.profile")) {generatorArgs.add("--cpu-prof");generatorArgs.add("--cpu-prof-dir="+directory);}
            generatorArgs.add("../yjs-codec/scripts/cluster-load.mjs");generatorArgs.add(config.toString());
            Process generator = new ProcessBuilder(generatorArgs)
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
            var durableChecks = new ArrayList<Map<String,Object>>();
            for (var run : report.path("cases")) {
                if (!"PASSED".equals(run.path("status").asText())) continue;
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
        } finally {
            for (var child : children) if (child.isAlive()) {
                child.getOutputStream().close();
                if (!child.waitFor(10, TimeUnit.SECONDS)) { child.destroyForcibly(); child.waitFor(10, TimeUnit.SECONDS); }
            }
            boolean stopped = children.stream().noneMatch(Process::isAlive);
            if (stopped) fixture.cleanup(); // Never clean while an owned child can still write.
            Files.writeString(directory.resolve("cleanup.json"), JSON.writeValueAsString(Map.of("completed", stopped, "at", Instant.now().toString())));
            assertTrue(stopped, "An owned child is still running; test data retained");
            System.out.println("Cluster load report: " + directory);
        }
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
                "../yjs-codec/scripts/experiment-router.mjs",config.toString())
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
