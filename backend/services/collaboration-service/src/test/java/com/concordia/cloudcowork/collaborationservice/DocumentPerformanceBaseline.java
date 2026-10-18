package com.concordia.cloudcowork.collaborationservice;

import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32C;

import static com.concordia.cloudcowork.collaborationservice.DocumentContentClusterTest.JSON;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in closed-loop diagnostic, NOT a production capacity benchmark. */
final class DocumentPerformanceBaseline {
    private final DocumentContentClusterTest fixture;
    private final Map<String, Sample> samples = new ConcurrentHashMap<>();
    private final Map<String, Integer> writerNodes = new ConcurrentHashMap<>();
    private final List<Long> crossNodeNanos = new CopyOnWriteArrayList<>();
    private final Map<String, List<Watermark>> progress = new ConcurrentHashMap<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Map<String, Object> report = new LinkedHashMap<>();
    private final Path output = Path.of("target", "performance-baseline.json");

    private static final class Sample {
        final byte[] payload;
        final long started = System.nanoTime();
        final CompletableFuture<Long> receipt = new CompletableFuture<>();
        volatile long receiptNanos;
        Sample(byte[] payload) { this.payload = payload; }
    }
    private static final class Watermark {
        final long sequence, time;
        Watermark(long sequence, long time) { this.sequence = sequence; this.time = time; }
    }

    DocumentPerformanceBaseline(DocumentContentClusterTest fixture) { this.fixture = fixture; }

    void run() throws Exception {
        int clients = bounded("benchmark.clients", 4, 2, 8);
        int edits = bounded("benchmark.edits", 20, 1, 200);
        int chars = bounded("benchmark.chars", 32, 16, 1024);
        int pauseMs = bounded("benchmark.pause-ms", 20, 0, 1000);
        int total = clients * edits;
        Files.createDirectories(output.getParent());
        report.put("status", "RUNNING");
        report.put("startedAt", Instant.now().toString());
        report.put("scope", fixture.scope);
        report.put("environment", Map.of("java", System.getProperty("java.version"),
                "os", System.getProperty("os.name"), "availableProcessors", Runtime.getRuntime().availableProcessors()));
        report.put("workload", Map.of("nodes", 2, "clients", clients, "editsPerClient", edits,
                "charactersPerEdit", chars, "pauseAfterReceiptMs", pauseMs,
                "pollIntervalMs", 100, "archiveIntervalMs", 1000, "totalUpdates", total));
        report.put("catchup", Map.of("syncMaxBatchesPerRound", 8, "syncRoundBudgetMs", 50,
                "archiveMaxBatchesPerDocument", 8, "archiveRoundBudgetMs", 250, "archiveCatchupIntervalMs", 100));
        report.put("limitations", List.of("Two Netty instances and load clients share one JVM; storage clients are shared",
                "Core authorization and ticket validation are controlled test doubles; no gateway/Nacos/MQ load",
                "Closed-loop senders wait for UPDATE_RECEIVED; results are not an open-loop capacity/SLA measurement",
                "No warmup exclusion; first-use/JIT costs are included",
                "Receiver timing ends at Java WebSocket callback, not browser Yjs apply/render",
                "Durable notification timing includes archive scheduling and PROGRESS delivery; not SQL commit time",
                "Single document and local Redis/PostgreSQL/codec; no production HA claim"));
        writeReport();
        try {
            JsonNode corpus = generate(clients, edits, chars);
            var a = fixture.node(100);
            var b = fixture.node(100);
            for (int i = 0; i < clients; i++) {
                var peer = fixture.connect(i % 2 == 0 ? a : b);
                writerNodes.put(peer.clientId, i % 2);
                progress.put(peer.clientId, new CopyOnWriteArrayList<>());
                int receiverNode = i % 2;
                peer.textObserver = (message, now) -> observeText(peer.clientId, message, now);
                peer.binaryObserver = (packet, now) -> observeBinary(receiverNode, packet, now);
            }
            // Use the real archive scheduler, not a benchmark-specific fast archive loop.
            ReflectionTestUtils.invokeMethod(fixture.archive, "start");
            long start = System.nanoTime();
            var gate = new CountDownLatch(1);
            try (var workers = Executors.newFixedThreadPool(clients)) {
                var jobs = new ArrayList<Future<?>>();
                for (int i = 0; i < clients; i++) {
                    final int writer = i;
                    jobs.add(workers.submit(() -> {
                        gate.await();
                        var peer = fixture.peers.get(writer);
                        for (int edit = 0; edit < edits; edit++) {
                            checkFailure();
                            assertFalse(peer.closed.isDone(), "Writer disconnected");
                            byte[] payload = Base64.getDecoder().decode(corpus.path("updates").get(writer).get(edit).asText());
                            var sample = new Sample(payload);
                            samples.put(key(peer.clientId, edit + 1), sample);
                            peer.update(edit + 1, payload);
                            sample.receipt.get(10, TimeUnit.SECONDS);
                            if (pauseMs > 0) Thread.sleep(pauseMs);
                        }
                        return null;
                    }));
                }
                gate.countDown();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                    for (var job : jobs) job.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } finally { jobs.forEach(job -> job.cancel(true)); workers.shutdownNow(); }
            }
            long receiptEnd = samples.values().stream().mapToLong(s -> s.started + s.receiptNanos).max().orElseThrow();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (System.nanoTime() < deadline) {
                checkFailure();
                if (fixture.peers.stream().allMatch(p -> p.received.size() == total &&
                        progress.get(p.clientId).stream().anyMatch(mark -> mark.sequence >= total))) break;
                assertTrue(fixture.peers.stream().noneMatch(p -> p.closed.isDone()), "Receiver disconnected");
                Thread.sleep(20);
            }
            checkFailure();
            List<Long> expectedSequences = java.util.stream.LongStream.rangeClosed(1, total).boxed().toList();
            var durableNanos = new ArrayList<Long>();
            for (var peer : fixture.peers) {
                assertEquals(expectedSequences, peer.received, "Missing, duplicate or reordered delivery to " + peer.clientId);
                assertFalse(peer.closed.isDone(), "Unexpected disconnect");
                for (int edit = 1; edit <= edits; edit++) {
                    Sample sample = samples.get(key(peer.clientId, edit));
                    long sequence = sample.receipt.join();
                    long durableAt = progress.get(peer.clientId).stream().filter(mark -> mark.sequence >= sequence)
                            .mapToLong(mark -> mark.time).min().orElseThrow(() -> new AssertionError("Missing durable notification"));
                    durableNanos.add(durableAt - sample.started);
                }
            }
            assertEquals(total, fixture.logs.head(10));
            var snapshot = fixture.mapper.snapshot(10, false, false);
            assertEquals(total, snapshot.getServerSeq());
            assertEquals(total, fixture.jdbc.queryForObject(
                    "SELECT count(*) FROM collaboration.document_update WHERE scope=? AND document_id=10", Integer.class, fixture.scope));
            var request = HttpRequest.newBuilder(URI.create("http://localhost:18090/materialize"))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .header("X-Codec-Token", "local-codec-development-token")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                            "snapshot", Base64.getEncoder().encodeToString(snapshot.getPayload()), "updates", List.of())))).build();
            var response = fixture.http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals(corpus.path("expectedText").asText(), JSON.readTree(response.body()).path("text").asText(),
                    "Persisted Yjs snapshot must materialize every generated edit");
            assertEquals((clients / 2) * (clients - clients / 2) * 2 * edits, crossNodeNanos.size());
            report.put("status", "PASSED");
            report.put("receiptLatencyMs", distribution(samples.values().stream().map(s -> s.receiptNanos).toList()));
            report.put("crossNodeDeliveryLatencyMs", distribution(crossNodeNanos));
            report.put("durableNotificationLatencyMs", distribution(durableNanos));
            report.put("acceptedUpdatesPerSecond", total * 1_000_000_000.0 / (receiptEnd - start));
            report.put("verifiedDeliveries", total * clients);
            report.put("verifiedArchivedUpdates", total);
            report.put("verifiedTextCharacters", corpus.path("expectedText").asText().length());
        } catch (Exception | AssertionError error) {
            report.put("status", "FAILED");
            report.put("failureType", error.getClass().getSimpleName());
            throw error;
        } finally {
            report.put("finishedAt", Instant.now().toString());
            writeReport();
        }
        System.out.println("Content baseline report: " + output.toAbsolutePath());
    }

    private void observeText(String client, JsonNode message, long now) {
        try {
            String type = message.path("type").asText();
            if ("ERROR".equals(type)) throw new AssertionError("Server returned " + message.path("data").path("code").asText());
            if ("UPDATE_RECEIVED".equals(type)) {
                var data = message.path("data");
                Sample sample = Objects.requireNonNull(samples.get(key(client, data.path("clientSeq").asLong())));
                sample.receiptNanos = now - sample.started;
                sample.receipt.complete(Long.parseLong(data.path("serverSeq").asText()));
            } else if ("PROGRESS".equals(type)) {
                progress.get(client).add(new Watermark(Long.parseLong(message.path("data").path("archivedSeq").asText()), now));
            }
        } catch (Throwable error) { failure.compareAndSet(null, error); }
    }

    private void observeBinary(int receiverNode, byte[] packet, long now) {
        try {
            ByteBuffer header = ByteBuffer.wrap(packet);
            assertTrue(packet.length >= 64);
            assertEquals(0x4358, Short.toUnsignedInt(header.getShort(0)));
            assertEquals(2, packet[4]);
            assertEquals(10, header.getLong(8));
            String client = new UUID(header.getLong(32), header.getLong(40)).toString();
            Sample sample = Objects.requireNonNull(samples.get(key(client, header.getLong(48))));
            byte[] payload = Arrays.copyOfRange(packet, 64, packet.length);
            assertEquals(payload.length, header.getInt(56));
            CRC32C crc = new CRC32C(); crc.update(payload);
            assertEquals((int) crc.getValue(), header.getInt(60));
            assertArrayEquals(sample.payload, payload);
            if (writerNodes.get(client) != receiverNode) crossNodeNanos.add(now - sample.started);
        } catch (Throwable error) { failure.compareAndSet(null, error); }
    }

    private JsonNode generate(int clients, int edits, int chars) throws Exception {
        Path corpus = Path.of("target", "benchmark-corpus.json");
        var process = new ProcessBuilder(System.getProperty("benchmark.node", "node"),
                "../yjs-codec/scripts/benchmark-updates.mjs", Integer.toString(clients), Integer.toString(edits), Integer.toString(chars))
                .redirectOutput(corpus.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Yjs corpus generation timed out");
            assertEquals(0, process.exitValue(), "Run npm ci in yjs-codec before the baseline");
            return JSON.readTree(Files.readString(corpus));
        } finally { if (process.isAlive()) process.destroyForcibly(); }
    }
    private void checkFailure() {
        if (failure.get() != null) throw new AssertionError("Protocol observation failed", failure.get());
    }
    private static String key(String client, long sequence) { return client + ":" + sequence; }
    private static int bounded(String name, int fallback, int min, int max) {
        int value = Integer.parseInt(System.getProperty(name, Integer.toString(fallback)));
        if (value < min || value > max) throw new IllegalArgumentException(name + " must be " + min + ".." + max);
        return value;
    }
    private static Map<String, Object> distribution(List<Long> nanos) {
        long[] sorted = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
        assertTrue(sorted.length > 0);
        return Map.of("samples", sorted.length, "p50", percentile(sorted, .50), "p95", percentile(sorted, .95),
                "p99", percentile(sorted, .99), "max", sorted[sorted.length - 1] / 1_000_000.0);
    }
    private static double percentile(long[] sorted, double fraction) {
        return sorted[(int) Math.ceil(sorted.length * fraction) - 1] / 1_000_000.0;
    }
    private void writeReport() throws Exception {
        Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
    }
}
