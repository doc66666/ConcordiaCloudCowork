package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in real Core HTTP/JWT, ticket Redis, collaboration WebSocket, codec and archive flow.
 * No application is launched, no identity/permission dependency is mocked, and no MQ claim is made.
 *
 * Required environment: REAL_CORE_DOCUMENT_FLOW_IT=true and REAL_CORE_FLOW_{CORE_URL,WS_URL,
 * ARCHIVE_JDBC_URL,ARCHIVE_USER,ARCHIVE_PASSWORD,SCOPE,CODEC_URL,CODEC_TOKEN}.
 * The outer lifecycle must own disposable Core/archive databases and isolated Redis. Core must
 * apply its local seed (Alice's fixture login), use fixed routing to WS_URL, and publish no MQ.
 * Collaboration must enable content with SCOPE and use real Core discovery and ticket consumption.
 * This test closes its clients/connections, but intentionally leaves API-created fixture rows for
 * inspection and disposal by that outer lifecycle. It never deletes an existing database or keys.
 */
@EnabledIfEnvironmentVariable(named = "REAL_CORE_DOCUMENT_FLOW_IT", matches = "true")
class RealCoreDocumentFlowTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] ALPHA = HexFormat.of().parseHex("01016500040107636f6e74656e7405416c70686100");
    private static final byte[] BANG = HexFormat.of().parseHex("01016505846504012100");
    private final List<Peer> peers = new ArrayList<>();
    private HttpClient http;
    private URI core;
    private URI endpoint;
    private URI codec;
    private String codecToken;
    private long lastHeartbeat;

    @Test
    @Timeout(120)
    void realLoginAuthorizationTicketsEditsAndArchiveRemainConsistent() throws Exception {
        core = loopback(required("CORE_URL"), "http");
        endpoint = loopback(required("WS_URL"), "ws");
        codec = loopback(required("CODEC_URL"), "http");
        assertNull(endpoint.getRawQuery(), "WS_URL must not contain a pre-issued ticket");
        assertEquals("/realtime", endpoint.getPath());
        codecToken = required("CODEC_TOKEN");
        String scope = required("SCOPE");
        assertTrue(scope.matches("it-[a-z0-9-]{1,29}"), "Use a fresh isolated it-* document scope");
        String jdbcUrl = required("ARCHIVE_JDBC_URL");
        assertTrue(jdbcUrl.matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_]+(\\?.*)?"),
                "Archive verification must target the explicit loopback test database");
        var databaseProperties = new Properties();
        databaseProperties.setProperty("user", required("ARCHIVE_USER"));
        databaseProperties.setProperty("password", required("ARCHIVE_PASSWORD"));
        databaseProperties.setProperty("connectTimeout", "3");
        databaseProperties.setProperty("socketTimeout", "5");

        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
             var database = DriverManager.getConnection(jdbcUrl, databaseProperties)) {
            http = client;
            database.setReadOnly(true);
            try {
                String owner = login("alice@concordia.local", "DevPass123!");
                api(null, "/auth/me", "GET", null, 401);
                assertEquals("1001", api(owner, "/auth/me", "GET", null, 200).path("data").asText());
                long workspace = api(owner, "/workspaces", "POST",
                        Map.of("name", "Real document flow " + UUID.randomUUID()), 201).path("data").path("id").asLong();
                assertTrue(workspace > 0);
                long document = api(owner, "/workspaces/" + workspace + "/nodes", "POST",
                        Map.of("name", "whole-chain fixture", "type", "DOCUMENT"), 201).path("data").path("id").asLong();
                assertTrue(document > 0);

                String outsiderEmail = "real-flow-" + UUID.randomUUID() + "@example.test";
                String outsiderPassword = "Flow-" + UUID.randomUUID();
                api(null, "/auth/register", "POST", Map.of("email", outsiderEmail,
                        "password", outsiderPassword, "displayName", "isolated outside member"), 200);
                String outsider = login(outsiderEmail, outsiderPassword);
                var denied = api(outsider, "/documents/" + document + "/ws-tickets", "POST",
                        ticketBody(UUID.randomUUID().toString()), 404);
                assertEquals("DOCUMENT_NOT_FOUND", denied.path("code").asText());
                api(null, "/documents/" + document + "/ws-tickets", "POST",
                        ticketBody(UUID.randomUUID().toString()), 401);
                rejectHandshake(URI.create(endpoint + "?ticket=invalid"));

                String writerId = UUID.randomUUID().toString();
                URI firstTicket = ticket(owner, document, writerId);
                Peer writer = connect(firstTicket, document, writerId);
                join(writer);
                rejectHandshake(firstTicket); // The real Redis ticket must be single-use.
                String observerId = UUID.randomUUID().toString();
                Peer observer = connect(ticket(owner, document, observerId), document, observerId);
                join(observer);
                assertEquals(0, writer.snapshotSeq);
                assertEquals(0, observer.snapshotSeq);

                writer.update(1, ALPHA);
                await(() -> writer.hasReceipt(1, "APPENDED") && writer.lastSeq == 1 && observer.lastSeq == 1,
                        10, "first real edit and delivery");
                writer.update(2, BANG);
                await(() -> writer.hasReceipt(2, "APPENDED") && writer.lastSeq == 2 && observer.lastSeq == 2,
                        10, "dependent edit and delivery");
                writer.update(1, ALPHA);
                await(() -> writer.hasReceipt(1, "DUPLICATE"), 10, "idempotent replay receipt");

                awaitArchive(database, scope, document);
                assertEquals(List.of(1L, 2L), writer.sequences);
                assertEquals(List.of(1L, 2L), observer.sequences);
                assertEquals("Alpha!", materialize(writer.snapshot.toByteArray(), writer.payloads));
                assertEquals("Alpha!", materialize(observer.snapshot.toByteArray(), observer.payloads));
                verifyArchive(database, scope, document, writerId);

                String rejoinId = UUID.randomUUID().toString();
                Peer rejoined = connect(ticket(owner, document, rejoinId), document, rejoinId);
                join(rejoined);
                await(() -> rejoined.lastSeq == 2, 10, "fresh client's durable snapshot plus tail");
                assertEquals("Alpha!", materialize(rejoined.snapshot.toByteArray(), rejoined.payloads));
                assertEquals(2, rejoined.snapshotSeq + rejoined.sequences.size());
                peers.forEach(Peer::assertHealthy);
                System.out.println("REAL_CORE_DOCUMENT_FLOW_VERIFIED workspace=" + workspace
                        + " document=" + document + " scope=" + scope
                        + " archivedUpdates=2 realCore=true realTickets=true mq=false");
            } finally {
                peers.forEach(peer -> { if (peer.socket != null) peer.socket.abort(); });
            }
        }
    }

    private URI ticket(String owner, long document, String clientId) throws Exception {
        var body = api(owner, "/documents/" + document + "/ws-tickets", "POST", ticketBody(clientId), 201);
        var data = body.path("data");
        assertTrue(data.path("expiresInSeconds").asInt() > 0);
        URI issued = loopback(data.path("webSocketUrl").asText(), "ws");
        assertEquals(endpoint.getHost(), issued.getHost());
        assertEquals(endpoint.getPort(), issued.getPort());
        assertEquals(endpoint.getPath(), issued.getPath());
        assertNotNull(issued.getRawQuery());
        assertTrue(issued.getRawQuery().matches("ticket=[A-Za-z0-9_-]{43}"));
        return issued;
    }

    private static Map<String, String> ticketBody(String clientId) {
        return Map.of("deviceId", UUID.randomUUID().toString(), "clientInstanceId", clientId);
    }

    private String login(String email, String password) throws Exception {
        var data = api(null, "/auth/login", "POST", Map.of("email", email, "password", password), 200).path("data");
        assertEquals("Bearer", data.path("tokenType").asText());
        String access = data.path("accessToken").asText();
        assertFalse(access.isBlank(), "Login must return a real access token");
        return access;
    }

    private JsonNode api(String token, String path, String method, Object body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(core.resolve("/api/v1" + path)).timeout(Duration.ofSeconds(8));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        var parsed = JSON.readTree(response.body());
        assertEquals(expected, response.statusCode(), method + " " + path + " code=" + parsed.path("code").asText());
        if (expected < 400) assertEquals("OK", parsed.path("code").asText());
        if (path.endsWith("/ws-tickets") && expected == 201)
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
        return parsed;
    }

    private Peer connect(URI ticket, long document, String clientId) throws Exception {
        var peer = new Peer(document, clientId);
        peers.add(peer);
        peer.socket = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3))
                .header("Origin", "http://localhost:5173").buildAsync(ticket, peer).get(5, TimeUnit.SECONDS);
        await(() -> peer.hasType("HELLO"), 5, "authenticated HELLO");
        return peer;
    }

    private void rejectHandshake(URI ticket) throws Exception {
        var unexpected = new java.util.concurrent.atomic.AtomicReference<WebSocket>();
        try {
            var rejected = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3))
                    .header("Origin", "http://localhost:5173").buildAsync(ticket, new WebSocket.Listener() {
                        @Override public void onOpen(WebSocket socket) { unexpected.set(socket); socket.abort(); }
                    });
            var failure = assertThrows(ExecutionException.class, () -> rejected.get(5, TimeUnit.SECONDS));
            assertInstanceOf(WebSocketHandshakeException.class, failure.getCause());
            assertEquals(401, ((WebSocketHandshakeException) failure.getCause()).getResponse().statusCode());
        } finally {
            if (unexpected.get() != null) unexpected.get().abort();
        }
    }

    private void join(Peer peer) throws Exception {
        peer.control("JOIN", Map.of("documentId", Long.toString(peer.document),
                "clientInstanceId", peer.clientId, "lastSeenServerSeq", "0", "schemaVersion", 1, "recoveryAware", true));
        await(() -> peer.ready, 12, "real Core authorization and content sync");
        assertTrue(peer.hasType("JOIN_ACCEPTED"));
        var joined = peer.messages.stream().filter(m -> "JOIN_ACCEPTED".equals(m.path("type").asText())).findFirst().orElseThrow();
        // The workspace creator is OWNER; RealtimeTextHandler maps OWNER/ADMIN to MANAGE.
        assertEquals("MANAGE", joined.path("data").path("accessMode").asText());
    }

    private void awaitArchive(Connection database, String scope, long document) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        do {
            heartbeat();
            try (var query = database.prepareStatement(
                    "SELECT archived_seq FROM collaboration.document_state WHERE scope=? AND document_id=?")) {
                query.setQueryTimeout(3); query.setString(1, scope); query.setLong(2, document);
                try (var rows = query.executeQuery()) {
                    if (rows.next() && rows.getLong(1) == 2) return;
                }
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        fail("Two accepted updates did not become durable within 25 seconds");
    }

    private void verifyArchive(Connection database, String scope, long document, String writer) throws Exception {
        // One read-only repeatable-read snapshot keeps metadata and raw tail consistent with compaction.
        database.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        database.setAutoCommit(false);
        try {
            long snapshotSeq;
            byte[] snapshot;
            try (var query = database.prepareStatement(
                    "SELECT archived_seq,snapshot_seq,snapshot FROM collaboration.document_state WHERE scope=? AND document_id=?")) {
                query.setQueryTimeout(3); query.setString(1, scope); query.setLong(2, document);
                try (var rows = query.executeQuery()) {
                    assertTrue(rows.next()); assertEquals(2, rows.getLong(1));
                    snapshotSeq = rows.getLong(2); snapshot = rows.getBytes(3);
                    assertTrue(snapshotSeq >= 0 && snapshotSeq <= 2);
                }
            }
            var tail = new ArrayList<byte[]>();
            int count = 0;
            try (var query = database.prepareStatement(
                    "SELECT server_seq,client_instance_id,client_seq,payload FROM collaboration.document_update"
                            + " WHERE scope=? AND document_id=? ORDER BY server_seq")) {
                query.setQueryTimeout(3); query.setString(1, scope); query.setLong(2, document);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        count++;
                        assertEquals(count, rows.getLong(1));
                        assertEquals(writer, rows.getString(2));
                        assertEquals(count, rows.getLong(3));
                        byte[] payload = rows.getBytes(4);
                        assertArrayEquals(count == 1 ? ALPHA : BANG, payload);
                        if (rows.getLong(1) > snapshotSeq) tail.add(payload);
                    }
                }
            }
            assertEquals(2, count, "Replay must not add a third durable row");
            assertEquals("Alpha!", materialize(snapshot, tail));
        } finally {
            database.rollback();
            database.setAutoCommit(true);
        }
    }

    private String materialize(byte[] snapshot, List<byte[]> updates) throws Exception {
        var request = HttpRequest.newBuilder(codec.resolve("/materialize")).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").header("X-Codec-Token", codecToken)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "snapshot", Base64.getEncoder().encodeToString(snapshot),
                        "updates", updates.stream().map(Base64.getEncoder()::encodeToString).toList())))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "Real codec materialization failed");
        var result = JSON.readTree(response.body());
        assertFalse(result.has("error"));
        return result.path("text").asText();
    }

    private void await(BooleanSupplier condition, int seconds, String operation) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            heartbeat();
            Thread.sleep(20);
        }
        peers.forEach(Peer::assertHealthy);
        assertTrue(condition.getAsBoolean(), "Timed out: " + operation);
    }

    private void heartbeat() {
        peers.forEach(Peer::assertHealthy);
        long now = System.nanoTime();
        if (now - lastHeartbeat > TimeUnit.SECONDS.toNanos(3)) {
            for (var peer : peers) if (peer.ready) peer.control("PING", Map.of());
            lastHeartbeat = now;
        }
    }

    private static String required(String suffix) {
        String value = System.getenv("REAL_CORE_FLOW_" + suffix);
        assertNotNull(value, "Missing REAL_CORE_FLOW_" + suffix);
        assertFalse(value.isBlank(), "Blank REAL_CORE_FLOW_" + suffix);
        return value;
    }

    private static URI loopback(String value, String scheme) {
        URI uri = URI.create(value);
        assertEquals(scheme, uri.getScheme());
        assertTrue(List.of("127.0.0.1", "localhost").contains(uri.getHost()), "Only explicit loopback fixtures are allowed");
        assertNull(uri.getRawUserInfo()); assertNull(uri.getRawFragment());
        assertTrue(uri.getPort() > 0, "Use an explicit isolated test port");
        return uri;
    }

    private static final class Peer implements WebSocket.Listener {
        final long document;
        final String clientId;
        final List<JsonNode> messages = new CopyOnWriteArrayList<>();
        final List<Long> sequences = new CopyOnWriteArrayList<>();
        final List<byte[]> payloads = new CopyOnWriteArrayList<>();
        final ByteArrayOutputStream snapshot = new ByteArrayOutputStream();
        final ByteArrayOutputStream binary = new ByteArrayOutputStream();
        final StringBuilder text = new StringBuilder();
        volatile WebSocket socket;
        volatile Throwable failure;
        volatile boolean closed;
        volatile boolean ready;
        volatile long snapshotSeq;
        volatile long lastSeq;
        private CompletableFuture<?> writes = CompletableFuture.completedFuture(null);

        Peer(long document, String clientId) { this.document = document; this.clientId = clientId; }
        @Override public void onOpen(WebSocket socket) { this.socket = socket; socket.request(1); }
        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence part, boolean last) {
            try {
                assertTrue(text.length() + part.length() <= 65536, "Unexpected large control frame");
                text.append(part);
                if (last) {
                    JsonNode message = JSON.readTree(text.toString()); text.setLength(0);
                    assertTrue(messages.size() < 256, "Unexpected control-message flood");
                    messages.add(message);
                    String type = message.path("type").asText();
                    var data = message.path("data");
                    assertNotEquals("ERROR", type, "Realtime error code=" + data.path("code").asText());
                    if ("SNAPSHOT_BEGIN".equals(type)) snapshotSeq = Long.parseLong(data.path("serverSeq").asText());
                    if ("SNAPSHOT_CHUNK".equals(type)) {
                        assertEquals(snapshot.size(), data.path("offset").asInt());
                        snapshot.writeBytes(Base64.getDecoder().decode(data.path("payload").asText()));
                        assertTrue(snapshot.size() <= 1024 * 1024, "Unexpected large snapshot for tiny fixture");
                    }
                    if ("SNAPSHOT_END".equals(type)) {
                        assertEquals(snapshotSeq, Long.parseLong(data.path("serverSeq").asText()));
                        lastSeq = snapshotSeq;
                        control("APPLIED", Map.of("serverSeq", Long.toString(lastSeq)));
                    }
                    if ("SYNC_READY".equals(type)) ready = true;
                }
            } catch (Throwable error) { failure = error; }
            socket.request(1);
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer part, boolean last) {
            try {
                assertTrue(binary.size() + part.remaining() <= 1024 * 1024 + 64);
                byte[] bytes = new byte[part.remaining()]; part.get(bytes); binary.writeBytes(bytes);
                if (last) {
                    byte[] packet = binary.toByteArray(); binary.reset();
                    assertTrue(packet.length >= 64);
                    var header = ByteBuffer.wrap(packet);
                    assertEquals((short) 0x4358, header.getShort(0));
                    assertEquals(0, packet[2]); assertEquals(1, packet[3]); assertEquals(2, packet[4]);
                    assertEquals(64, header.getShort(6));
                    assertEquals(document, header.getLong(8)); assertEquals(0, header.getLong(16));
                    long sequence = header.getLong(24);
                    assertEquals(lastSeq + 1, sequence, "Delivery must be contiguous and non-duplicated");
                    byte[] payload = Arrays.copyOfRange(packet, 64, packet.length);
                    assertEquals(payload.length, header.getInt(56));
                    var crc = new CRC32C(); crc.update(payload);
                    assertEquals(crc.getValue(), Integer.toUnsignedLong(header.getInt(60)));
                    assertTrue(sequences.size() < 3, "Tiny fixture must not receive unrelated content");
                    payloads.add(payload); sequences.add(sequence); lastSeq = sequence;
                    control("APPLIED", Map.of("serverSeq", Long.toString(sequence)));
                }
            } catch (Throwable error) { failure = error; }
            socket.request(1);
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closed = true; return CompletableFuture.completedFuture(null);
        }
        @Override public void onError(WebSocket socket, Throwable error) { failure = error; }
        synchronized void control(String type, Object data) {
            String body = JSON.writeValueAsString(Map.of("v", "0.1", "type", type,
                    "requestId", UUID.randomUUID().toString(), "data", data));
            writes = writes.thenCompose(ignored -> socket.sendText(body, true));
            writes.whenComplete((ignored, error) -> { if (error != null) failure = error; });
        }
        void update(long sequence, byte[] payload) throws Exception {
            var id = UUID.fromString(clientId); var crc = new CRC32C(); crc.update(payload);
            var frame = ByteBuffer.allocate(64 + payload.length).putShort((short) 0x4358).put((byte) 0).put((byte) 1)
                    .put((byte) 1).put((byte) 0).putShort((short) 64).putLong(document).putLong(0).putLong(0)
                    .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).putLong(sequence)
                    .putInt(payload.length).putInt((int) crc.getValue()).put(payload);
            frame.flip();
            CompletableFuture<?> sent;
            synchronized (this) {
                writes = writes.thenCompose(ignored -> socket.sendBinary(frame, true));
                sent = writes;
            }
            sent.get(5, TimeUnit.SECONDS);
        }
        boolean hasType(String type) { return messages.stream().anyMatch(m -> type.equals(m.path("type").asText())); }
        boolean hasReceipt(long sequence, String status) {
            return messages.stream().anyMatch(m -> "UPDATE_RECEIVED".equals(m.path("type").asText())
                    && sequence == m.path("data").path("clientSeq").asLong()
                    && status.equals(m.path("data").path("status").asText()));
        }
        void assertHealthy() {
            if (failure != null) throw new AssertionError("Real WebSocket client failed", failure);
            assertFalse(closed, "Real WebSocket closed before the flow completed");
        }
    }
}
