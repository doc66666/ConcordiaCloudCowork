package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import com.concordia.cloudcowork.collaborationservice.service.WsTicketService;
import com.concordia.cloudcowork.collaborationservice.service.impl.WsTicketServiceImpl;
import com.concordia.cloudcowork.collaborationservice.service.impl.ConnectionRegistryServiceImpl;
import com.concordia.cloudcowork.collaborationservice.exception.WsTicketUnavailableException;
import io.netty.channel.Channel;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSessionService;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.cloud.nacos.discovery.enabled=false")
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "COLLAB_REDIS_TEST", matches = "true")
class TicketHandshakeIntegrationTest {
    @Autowired WsTicketService tickets;
    @Autowired StringRedisTemplate redis;
    @Autowired ObjectMapper json;
    @Autowired DocumentSessionService sessions;
    @Autowired RealtimeMessageCodec codec;
    RealtimeServer server;
    HttpClient client;
    int port;
    List<String> keys = new ArrayList<>();
    List<WebSocket> sockets = new ArrayList<>();

    @BeforeEach void start() throws Exception {
        server = new RealtimeServer(0, tickets, "http://localhost:5173", sessions, codec, new ConnectionRegistryServiceImpl());
        server.start();
        port = ((InetSocketAddress)((Channel)ReflectionTestUtils.getField(server, "serverChannel")).localAddress()).getPort();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }
    @AfterEach void stop() {
        sockets.forEach(WebSocket::abort);
        server.stop(); client.close();
        keys.forEach(redis::delete);
    }
    String issue(boolean expired) {
        var d = WsTicketServiceTest.data();
        if (expired) { d.setIssuedAt(Instant.now().minusSeconds(60)); d.setExpiresAt(Instant.now().minusSeconds(30)); }
        byte[] bytes = new byte[32]; new java.security.SecureRandom().nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String key = WsTicketServiceImpl.redisKey(ticket); keys.add(key);
        redis.opsForValue().set(key, json.writeValueAsString(d), Duration.ofSeconds(30));
        return ticket;
    }
    CompletableFuture<WebSocket> connect(String path, String origin, WebSocket.Listener listener) {
        var builder = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        if (origin != null) builder.header("Origin", origin);
        return builder.buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener);
    }
    void rejected(String path, String origin, int status) {
        var e = assertThrows(CompletionException.class, () -> connect(path, origin, new WebSocket.Listener() {}).join());
        var failure = assertInstanceOf(WebSocketHandshakeException.class, e.getCause());
        assertEquals(status, failure.getResponse().statusCode());
    }

    @Test void validTicketUpgradesAndSendsHelloButCannotBeReplayed() throws Exception {
        String ticket = issue(false);
        var reply = new CompletableFuture<String>();
        var text = new StringBuilder();
        var socket = connect("/realtime?ticket=" + ticket, "http://localhost:5173", new WebSocket.Listener() {
            @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                text.append(data); if (last) reply.complete(text.toString()); ws.request(1); return null;
            }
        }).get(5, TimeUnit.SECONDS);
        sockets.add(socket);
        assertEquals("HELLO", json.readTree(reply.get(5, TimeUnit.SECONDS)).path("type").asText());
        assertFalse(redis.hasKey(WsTicketServiceImpl.redisKey(ticket)));
        rejected("/realtime?ticket=" + ticket, "http://localhost:5173", 401);
    }

    @Test void missingForgedExpiredAndDuplicateTicketsAreRejected() {
        rejected("/realtime", "http://localhost:5173", 401);
        rejected("/realtime?ticket=fake", "http://localhost:5173", 401);
        rejected("/realtime?ticket=" + issue(true), "http://localhost:5173", 401);
        String ticket = issue(false);
        rejected("/realtime?ticket=" + ticket + "&ticket=" + ticket, "http://localhost:5173", 401);
        assertTrue(redis.hasKey(WsTicketServiceImpl.redisKey(ticket)));
    }

    @Test void wrongOriginOrPathDoesNotBurnValidTicket() {
        String ticket = issue(false);
        rejected("/realtime?ticket=" + ticket, "http://evil.example", 403);
        rejected("/realtime?ticket=" + ticket, null, 403);
        rejected("/realtime-extra?ticket=" + ticket, "http://localhost:5173", 404);
        assertTrue(redis.hasKey(WsTicketServiceImpl.redisKey(ticket)));
    }

    @Test void concurrentHandshakesUsingOneTicketHaveExactlyOneWinner() {
        String path = "/realtime?ticket=" + issue(false);
        var first = connect(path, "http://localhost:5173", new WebSocket.Listener() {});
        var second = connect(path, "http://localhost:5173", new WebSocket.Listener() {});
        int winners = 0;
        for (var attempt : List.of(first, second)) {
            try { sockets.add(attempt.join()); winners++; }
            catch (CompletionException e) {
                assertEquals(401, assertInstanceOf(WebSocketHandshakeException.class, e.getCause()).getResponse().statusCode());
            }
        }
        assertEquals(1, winners);
    }

    @Test void redisFailureReturns503BeforeUpgrade() throws Exception {
        server.stop();
        server = new RealtimeServer(0, ticket -> { throw new WsTicketUnavailableException(); }, "http://localhost:5173",
                sessions, codec, new ConnectionRegistryServiceImpl());
        server.start();
        port = ((InetSocketAddress)((Channel)ReflectionTestUtils.getField(server, "serverChannel")).localAddress()).getPort();
        rejected("/realtime?ticket=" + WsTicketServiceTest.TICKET, "http://localhost:5173", 503);
    }
}
