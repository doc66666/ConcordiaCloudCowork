package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.service.impl.ConnectionRegistryServiceImpl;

import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentAccessClient;
import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentFeignClient;
import feign.Feign;
import feign.Request;
import feign.Retryer;
import feign.codec.StringDecoder;
import org.springframework.cloud.openfeign.support.ResponseEntityDecoder;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentSessionServiceImpl;
import com.concordia.cloudcowork.collaborationservice.service.impl.PermissionInvalidationServiceImpl;
import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType;
import com.sun.net.httpserver.HttpServer;
import io.netty.channel.Channel;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 HTTP + 真实 WebSocket，不需要浏览器；core 响应用受控 HTTP 服务注入。 */
class RealtimeJoinTest {
    final JsonMapper json = JsonMapper.builder().build();
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger status = new AtomicInteger(200);
    final AtomicReference<String> authThread = new AtomicReference<>();
    final AtomicBoolean block = new AtomicBoolean();
    final AtomicLong permissionVersion = new AtomicLong(20);
    final AtomicReference<String> role = new AtomicReference<>("EDITOR");
    final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), responded = new CountDownLatch(1);
    final CountDownLatch blockedEntered = new CountDownLatch(1);
    final List<Connection> connections = new ArrayList<>();
    HttpServer core;
    CoreDocumentAccessClient accessClient;
    DocumentSessionServiceImpl sessions;
    ConnectionRegistryServiceImpl registry;
    RealtimeServer server;
    HttpClient browser;
    ExecutorService httpWorkers;
    int port;

    @BeforeEach void start() throws Exception {
        core = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newCachedThreadPool();
        core.setExecutor(httpWorkers);
        core.createContext("/internal/v1/documents/10/access", exchange -> {
            // 模拟 SQL 在语句开始取得的权限快照，暂停期间的变更不修改这个返回结果。
            long responseVersion = permissionVersion.get();
            String responseRole = role.get();
            calls.incrementAndGet(); entered.countDown();
            if (block.get()) {
                blockedEntered.countDown();
                try { release.await(4, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            int responseStatus = status.get();
            if (!"service-test-key".equals(exchange.getRequestHeaders().getFirst("X-Internal-Service-Token"))) responseStatus = 403;
            String query = exchange.getRequestURI().getQuery();
            List<String> parameters = query == null ? List.of() : Arrays.asList(query.split("&"));
            if (parameters.size() != 3 || !parameters.contains("userId=8") || !parameters.contains("workspaceId=7")
                    || !parameters.contains("sessionId=11111111-1111-4111-8111-111111111111")) responseStatus = 400;
            byte[] body = (responseStatus == 200
                    ? "{\"code\":\"OK\",\"data\":{\"documentId\":10,\"workspaceId\":7,\"role\":\"" + responseRole + "\",\"permissionVersion\":" + responseVersion + "}}"
                    : "{\"code\":\"DOCUMENT_NOT_FOUND\",\"message\":\"private database details\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, body.length);
            exchange.getResponseBody().write(body); exchange.close(); responded.countDown();
        });
        core.start();
        CoreDocumentFeignClient feignClient = Feign.builder()
                .contract(new SpringMvcContract())
                .decoder(new ResponseEntityDecoder(new StringDecoder()))
                .retryer(Retryer.NEVER_RETRY)
                .options(new Request.Options(2, TimeUnit.SECONDS, 2, TimeUnit.SECONDS, false))
                .target(CoreDocumentFeignClient.class, "http://127.0.0.1:" + core.getAddress().getPort());
        accessClient = spy(new CoreDocumentAccessClient(feignClient, json, "service-test-key"));
        doAnswer(invocation -> { authThread.set(Thread.currentThread().getName()); return invocation.callRealMethod(); })
                .when(accessClient).check(anyLong(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.nullable(String.class));
        sessions = new DocumentSessionServiceImpl(accessClient);
        registry = new ConnectionRegistryServiceImpl();
        server = new RealtimeServer(0, ticket -> WsTicketServiceTest.data(), "http://localhost:5173",
                sessions, new RealtimeMessageCodec(), registry);
        server.start();
        port = ((InetSocketAddress)((Channel)ReflectionTestUtils.getField(server, "serverChannel")).localAddress()).getPort();
        browser = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @AfterEach void stop() {
        release.countDown(); connections.forEach(c -> c.ws.abort());
        if (server != null) server.stop();
        if (browser != null) browser.close();
        if (core != null) core.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
    }

    Connection connect() throws Exception {
        var c = new Connection();
        c.ws = browser.newWebSocketBuilder().header("Origin", "http://localhost:5173")
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/realtime?ticket=test"), c).get(5, TimeUnit.SECONDS);
        connections.add(c);
        assertEquals("HELLO", c.next().path("type").asText());
        return c;
    }

    String joinMessage(String documentId) {
        return json.writeValueAsString(Map.of("v", "0.1", "type", "JOIN", "requestId", UUID.randomUUID().toString(),
                "data", Map.of("documentId", documentId, "clientInstanceId", WsTicketServiceTest.data().getClientInstanceId(),
                        "lastSeenServerSeq", "0", "schemaVersion", 1, "futureOptionalField", "ignored")));
    }

    @Test void eventClosesAllOldTabsAndCleansRegistryWithoutBlockingConsumer() throws Exception {
        var first = connect(); var second = connect();
        first.send(joinMessage("10")); first.next(); second.send(joinMessage("10")); second.next();
        assertEquals(2, registry.findConnections(7, 8).size());
        new PermissionInvalidationServiceImpl(registry).invalidate(permissionEvent(21)).get(3, TimeUnit.SECONDS);
        assertError(first.next(), "DOCUMENT_NOT_ACCESSIBLE"); assertError(second.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, first.closed.get(3, TimeUnit.SECONDS)); assertEquals(4403, second.closed.get(3, TimeUnit.SECONDS));
        waitCount(0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!registry.findConnections(7, 8).isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(registry.findConnections(7, 8).isEmpty());
        assertEquals(21, registry.getChangeVersion(7, 8));
    }

    @Test void sessionRevocationClosesJoinedAndWaitingSocketsWithoutAffectingOtherSession() throws Exception {
        var joined = connect(); joined.send(joinMessage("10")); joined.next();
        var waiting = connect();
        var invalidations = new PermissionInvalidationServiceImpl(registry);
        var event = permissionEvent(21); event.setEventType(PermissionEventType.LOGIN_SESSION_REVOKED);
        event.setWorkspaceId(null); event.setWorkspacePermissionVersion(null);
        event.setSessionId("22222222-2222-4222-8222-222222222222");
        invalidations.invalidate(event).get(3, TimeUnit.SECONDS);
        assertFalse(joined.closed.isDone()); assertFalse(waiting.closed.isDone());
        event.setSessionId(WsTicketServiceTest.data().getSessionId());
        invalidations.invalidate(event).get(3, TimeUnit.SECONDS);
        assertError(joined.next(), "DOCUMENT_NOT_ACCESSIBLE"); assertError(waiting.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, joined.closed.get(3, TimeUnit.SECONDS)); assertEquals(4403, waiting.closed.get(3, TimeUnit.SECONDS));
        invalidations.invalidate(event).get(3, TimeUnit.SECONDS); // replay remains harmless
    }

    @Test void archiveFencesLateJoinAndClosesWaitingConnections() throws Exception {
        var event = permissionEvent(21); event.setEventType(PermissionEventType.WORKSPACE_ARCHIVED); event.setUserId(null);
        var waiting = connect();
        new PermissionInvalidationServiceImpl(registry).invalidate(event).get(3, TimeUnit.SECONDS);
        assertError(waiting.next(), "DOCUMENT_NOT_ACCESSIBLE"); assertEquals(4403, waiting.closed.get(3, TimeUnit.SECONDS));
        var late = connect(); late.send(joinMessage("10")); assertError(late.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, late.closed.get(3, TimeUnit.SECONDS));
    }

    @Test void delayedDuplicateEventsDoNotCloseFreshlyAuthorizedConnection() throws Exception {
        var invalidations = new PermissionInvalidationServiceImpl(registry);
        invalidations.invalidate(permissionEvent(21)).get(3, TimeUnit.SECONDS); // 当时没有连接。
        permissionVersion.set(22); role.set("VIEWER");
        var current = connect(); current.send(joinMessage("10"));
        assertEquals("VIEW", current.next().path("data").path("accessMode").asText());
        invalidations.invalidate(permissionEvent(20)).get(3, TimeUnit.SECONDS);
        invalidations.invalidate(permissionEvent(21)).get(3, TimeUnit.SECONDS);
        current.command("PING", Map.of()); assertEquals("PONG", current.next().path("type").asText());
        assertFalse(current.closed.isDone()); assertEquals(1, sessions.participantCount(10));
        assertEquals(21, registry.getChangeVersion(7, 8));
    }

    @Test void eventDuringJoinRejectsLateOldRpcResult() throws Exception {
        block.set(true); var current = connect(); current.send(joinMessage("10"));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        new PermissionInvalidationServiceImpl(registry).invalidate(permissionEvent(21)).get(3, TimeUnit.SECONDS);
        release.countDown();
        assertError(current.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, current.closed.get(3, TimeUnit.SECONDS)); assertEquals(0, sessions.participantCount(10));
    }

    @Test void eventBeforeHandshakeStillFencesLaterStaleJoin() throws Exception {
        new PermissionInvalidationServiceImpl(registry).invalidate(permissionEvent(21)).get(3, TimeUnit.SECONDS);
        var current = connect(); current.send(joinMessage("10"));
        assertError(current.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, current.closed.get(3, TimeUnit.SECONDS)); assertEquals(0, sessions.participantCount(10));
    }

    @Test void periodicCheckRevokesChangedRoleEvenWithoutMqEvent() throws Exception {
        enableFastPermissionChecks();
        var current = connect(); current.send(joinMessage("10")); current.next();
        permissionVersion.set(21); role.set("VIEWER");
        assertError(current.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, current.closed.get(3, TimeUnit.SECONDS)); assertEquals(0, sessions.participantCount(10));
        assertEquals(0, registry.getChangeVersion(7, 8));
    }

    @Test void periodicCheckFailureFailsClosed() throws Exception {
        enableFastPermissionChecks();
        var current = connect(); current.send(joinMessage("10")); current.next(); status.set(500);
        assertError(current.next(), "AUTHORIZATION_UNAVAILABLE");
        assertEquals(4503, current.closed.get(3, TimeUnit.SECONDS));
    }

    @Test void periodicCheckCanAdvanceVersionForUnchangedRole() throws Exception {
        enableFastPermissionChecks();
        var current = connect(); current.send(joinMessage("10")); current.next(); permissionVersion.set(21);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (calls.get() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
        // 等待 I/O 回调应用结果；最终以重复 JOIN 响应确认版本，无额外 JOIN 验权。
        JsonNode accepted;
        do {
            current.send(joinMessage("10")); accepted = current.next();
            if ("21".equals(accepted.path("data").path("permissionVersion").asText())) break;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertEquals("21", accepted.path("data").path("permissionVersion").asText());
        assertFalse(current.closed.isDone());
    }

    void enableFastPermissionChecks() throws Exception {
        server.stop(); ReflectionTestUtils.setField(server, "permissionCheckIntervalSeconds", 1); server.start();
        port = ((InetSocketAddress)((Channel)ReflectionTestUtils.getField(server, "serverChannel")).localAddress()).getPort();
    }

    static PermissionChangedEventDto permissionEvent(long version) {
        var event = new PermissionChangedEventDto(); event.setEventId(UUID.randomUUID());
        event.setWorkspaceId(7L); event.setUserId(8L); event.setWorkspacePermissionVersion(version);
        event.setEventType(PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED); event.setCreatedAt(java.time.Instant.now());
        return event;
    }

    @Test void joinsWithFreshPermissionAndCleansOnlyDisconnectedParticipant() throws Exception {
        var first = connect(); var second = connect();
        first.send(joinMessage("10"));
        var accepted = first.next();
        assertEquals("JOIN_ACCEPTED", accepted.path("type").asText());
        assertEquals("EDIT", accepted.path("data").path("accessMode").asText());
        assertEquals("20", accepted.path("data").path("permissionVersion").asText());
        assertFalse(accepted.path("data").path("contentSyncReady").asBoolean());
        assertTrue(authThread.get().startsWith("ticket-auth"), "Blocking RPC cannot run on I/O EventLoop");
        second.send(joinMessage("10")); assertEquals("JOIN_ACCEPTED", second.next().path("type").asText());
        assertEquals(2, sessions.participantCount(10));
        first.ws.abort(); waitCount(1);
        second.ws.abort(); waitCount(0);
    }

    @Test void repeatedJoinIsIdempotentAndCannotSwitchDocuments() throws Exception {
        var c = connect(); c.send(joinMessage("10")); c.next();
        c.send(joinMessage("10")); assertEquals("JOIN_ACCEPTED", c.next().path("type").asText());
        assertEquals(1, calls.get()); assertEquals(1, sessions.participantCount(10));
        c.send(joinMessage("11")); assertError(c.next(), "ONE_DOCUMENT_PER_CONNECTION");
        assertFalse(c.closed.isDone()); assertEquals(1, sessions.participantCount(10));
    }

    @Test void revokedPermissionProducesWsErrorThenCloseNotHttp() throws Exception {
        status.set(404); var c = connect(); c.send(joinMessage("10"));
        var error = c.next(); assertError(error, "DOCUMENT_NOT_ACCESSIBLE");
        assertFalse(error.toString().contains("private database details"));
        assertEquals(4403, c.closed.get(5, TimeUnit.SECONDS)); assertEquals(0, sessions.participantCount(10));
    }

    @Test void rpcFailureFailsClosedWithoutLeakingInternalResponse() throws Exception {
        status.set(500); var c = connect(); c.send(joinMessage("10"));
        var error = c.next(); assertError(error, "AUTHORIZATION_UNAVAILABLE");
        assertTrue(error.path("data").path("retryable").asBoolean());
        assertFalse(error.toString().contains("private database details"));
        assertEquals(4503, c.closed.get(5, TimeUnit.SECONDS)); assertEquals(0, sessions.participantCount(10));
    }

    @Test void boundDocumentAndClientCannotBeForgedBeforeRpc() throws Exception {
        var c = connect(); c.send(joinMessage("11")); assertError(c.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, c.closed.get(5, TimeUnit.SECONDS)); assertEquals(0, calls.get());
        var d = connect(); d.send(joinMessage("10").replace(WsTicketServiceTest.data().getClientInstanceId(), UUID.randomUUID().toString()));
        assertError(d.next(), "MALFORMED_CONTROL_FRAME"); assertEquals(0, calls.get());
    }

    @Test void badFramesHaveBoundedRetriesAndNumericIdsAreNotSilentlyCoerced() throws Exception {
        var c = connect();
        c.send(joinMessage("10").replace("\"documentId\":\"10\"", "\"documentId\":10"));
        assertError(c.next(), "MALFORMED_CONTROL_FRAME");
        c.send("not-json"); assertError(c.next(), "MALFORMED_CONTROL_FRAME");
        c.send(joinMessage("10").replace("\"v\":\"0.1\"", "\"v\":\"0.1\",\"v\":\"0.1\""));
        assertError(c.next(), "MALFORMED_CONTROL_FRAME"); assertEquals(4400, c.closed.get(5, TimeUnit.SECONDS));
        assertEquals(0, calls.get());
    }

    @Test void joinInFlightIsNotRepeatedAndLateRpcCannotRejoinDisconnectedChannel() throws Exception {
        block.set(true); var c = connect(); c.send(joinMessage("10"));
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        c.send(joinMessage("10")); assertError(c.next(), "JOIN_IN_PROGRESS");
        c.ws.abort(); release.countDown(); assertTrue(responded.await(3, TimeUnit.SECONDS));
        server.stop(); // drains worker callbacks and EventLoop cleanup before assertion
        assertEquals(1, calls.get()); assertEquals(0, sessions.participantCount(10));
        assertTrue(((Map<?, ?>)ReflectionTestUtils.getField(sessions, "sessions")).isEmpty());
    }

    @Test void leaveAcknowledgesThenClosesAndPingRequiresJoin() throws Exception {
        var c = connect();
        c.command("PING", Map.of()); assertError(c.next(), "JOIN_REQUIRED");
        c.send(joinMessage("10")); c.next();
        c.command("PING", Map.of()); assertEquals("PONG", c.next().path("type").asText());
        c.command("LEAVE", Map.of("documentId", "10")); assertEquals("LEAVE_OK", c.next().path("type").asText());
        assertEquals(1000, c.closed.get(5, TimeUnit.SECONDS)); waitCount(0);
    }

    @Test void noJoinWithinDeadlineClosesEvenIfClientSendsOtherMessages() throws Exception {
        var c = connect(); c.command("PING", Map.of()); assertError(c.next(), "JOIN_REQUIRED");
        assertError(c.next(8), "JOIN_TIMEOUT"); assertEquals(4408, c.closed.get(5, TimeUnit.SECONDS));
    }

    @Test void unsupportedProtocolAndOversizedControlFrameAreRejected() throws Exception {
        var c = connect(); c.send(joinMessage("10").replace("\"v\":\"0.1\"", "\"v\":\"0.2\""));
        assertError(c.next(), "PROTOCOL_VERSION_UNSUPPORTED"); assertEquals(4406, c.closed.get(5, TimeUnit.SECONDS));
        var d = connect(); d.send("x".repeat(32769)); assertError(d.next(), "CONTROL_FRAME_TOO_LARGE");
        assertEquals(4400, d.closed.get(5, TimeUnit.SECONDS));
    }

    void waitCount(int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (sessions.participantCount(10) != expected && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(expected, sessions.participantCount(10));
    }
    static void assertError(JsonNode node, String code) {
        assertEquals("ERROR", node.path("type").asText()); assertEquals(code, node.path("data").path("code").asText());
    }
    class Connection implements WebSocket.Listener {
        WebSocket ws;
        final BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder fragments = new StringBuilder();
        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            fragments.append(data);
            if (last) { messages.add(json.readTree(fragments.toString())); fragments.setLength(0); }
            socket.request(1); return null;
        }
        @Override public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) { closed.complete(statusCode); return null; }
        @Override public void onError(WebSocket socket, Throwable error) { closed.completeExceptionally(error); }
        void send(String text) throws Exception { ws.sendText(text, true).get(5, TimeUnit.SECONDS); }
        void command(String type, Object data) throws Exception { send(json.writeValueAsString(Map.of("v", "0.1",
                "type", type, "requestId", UUID.randomUUID().toString(), "data", data))); }
        JsonNode next() throws Exception { return next(5); }
        JsonNode next(int seconds) throws Exception { return Objects.requireNonNull(messages.poll(seconds, TimeUnit.SECONDS), "Missing WS response"); }
    }
}
