package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** 外部启动的真实 core + 两个真实 collaboration；必须使用隔离 DB/Redis/MQ 资源。 */
@EnabledIfEnvironmentVariable(named = "PERMISSION_E2E_CORE_URL", matches = ".+")
class PermissionEndToEndTest {
    final JsonMapper json = JsonMapper.builder().build();
    final List<Browser> browsers = new ArrayList<>();

    @Test
    @Timeout(90)
    void actualMembershipWritesPublishOutboxAndRevokeBothServices() throws Exception {
        String base = System.getenv("PERMISSION_E2E_CORE_URL");
        assertEquals("127.0.0.1", URI.create(base).getHost());
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var owner = api(http, base, null, "/auth/login", "POST",
                    Map.of("email", "alice@concordia.local", "password", "DevPass123!"), 200).get("data");
            String ownerToken = owner.get("accessToken").asText();
            String email = "permission-e2e-" + UUID.randomUUID() + "@example.test";
            String password = "E2e-" + UUID.randomUUID();
            api(http, base, null, "/auth/register", "POST", Map.of("email", email, "password", password,
                    "displayName", "permission e2e member"), 200);
            var login = api(http, base, null, "/auth/login", "POST", Map.of("email", email, "password", password), 200).get("data");
            String userToken = login.get("accessToken").asText(); long userId = login.get("id").asLong();
            long workspaceId = api(http, base, ownerToken, "/workspaces", "POST",
                    Map.of("name", "Permission E2E " + UUID.randomUUID()), 201).get("data").get("id").asLong();
            var invitation = api(http, base, ownerToken, "/workspaces/" + workspaceId + "/invitations", "POST",
                    Map.of("email", email, "role", "EDITOR", "expiresInHours", 168), 201).get("data");
            api(http, base, userToken, "/invitations/" + invitation.get("id").asText() + "/accept", "POST", null, 200);
            long documentId = api(http, base, ownerToken, "/workspaces/" + workspaceId + "/nodes", "POST",
                    Map.of("name", "permission fixture", "type", "DOCUMENT"), 201).get("data").get("id").asLong();

            var oldA = connect(http, base, userToken, documentId, 18092);
            var oldB = connect(http, base, userToken, documentId, 18094);
            assertEquals("EDIT", oldA.accepted.path("data").path("accessMode").asText());
            assertEquals("EDIT", oldB.accepted.path("data").path("accessMode").asText());
            api(http, base, ownerToken, "/workspaces/" + workspaceId + "/members/" + userId,
                    "PATCH", Map.of("role", "VIEWER"), 200);
            revoked(oldA); revoked(oldB);

            var currentA = connect(http, base, userToken, documentId, 18092);
            var currentB = connect(http, base, userToken, documentId, 18094);
            assertEquals("VIEW", currentA.accepted.path("data").path("accessMode").asText());
            assertEquals("VIEW", currentB.accepted.path("data").path("accessMode").asText());
            api(http, base, ownerToken, "/workspaces/" + workspaceId + "/members/" + userId,
                    "DELETE", null, 200);
            revoked(currentA); revoked(currentB);
            api(http, base, userToken, "/documents/" + documentId + "/ws-tickets", "POST",
                    Map.of("deviceId", UUID.randomUUID().toString(),
                            "clientInstanceId", UUID.randomUUID().toString()), 404);
            System.out.println("PERMISSION_ACTUAL_E2E_VERIFIED workspace=" + workspaceId + " user=" + userId
                    + " document=" + documentId + " role-change-and-removal=both-nodes-closed");
        } finally {
            browsers.forEach(browser -> { if (browser.socket != null) browser.socket.abort(); });
        }
    }

    JsonNode api(HttpClient http, String base, String token, String path, String method, Object body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/v1" + path)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        var result = json.readTree(response.body());
        assertEquals(expected, response.statusCode(), method + " " + path + " code=" + result.path("code").asText()
                + " message=" + result.path("message").asText());
        if (expected < 400) assertEquals("OK", result.path("code").asText());
        return result;
    }

    Browser connect(HttpClient http, String base, String token, long documentId, int port) throws Exception {
        String clientId = UUID.randomUUID().toString();
        String deviceId = UUID.randomUUID().toString();
        var ticket = api(http, base, token, "/documents/" + documentId + "/ws-tickets", "POST",
                Map.of("deviceId", deviceId, "clientInstanceId", clientId), 201).get("data");
        var issued = URI.create(ticket.get("webSocketUrl").asText());
        var uri = new URI("ws", null, "127.0.0.1", port, issued.getPath(), issued.getQuery(), null);
        var browser = new Browser(); browsers.add(browser);
        browser.socket = http.newWebSocketBuilder().header("Origin", "http://localhost:5173")
                .connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, browser).get(5, TimeUnit.SECONDS);
        assertEquals("HELLO", browser.next().path("type").asText());
        browser.socket.sendText(json.writeValueAsString(Map.of("v", "0.1", "type", "JOIN", "requestId", UUID.randomUUID().toString(),
                "data", Map.of("documentId", String.valueOf(documentId), "clientInstanceId", clientId,
                        "lastSeenServerSeq", "0", "schemaVersion", 1))), true).get(5, TimeUnit.SECONDS);
        browser.accepted = browser.next(); assertEquals("JOIN_ACCEPTED", browser.accepted.path("type").asText());
        return browser;
    }
    void revoked(Browser browser) throws Exception {
        var error = browser.next(); assertEquals("DOCUMENT_NOT_ACCESSIBLE", error.path("data").path("code").asText());
        assertEquals(4403, browser.closed.get(10, TimeUnit.SECONDS));
    }
    class Browser implements WebSocket.Listener {
        WebSocket socket; JsonNode accepted;
        final BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder text = new StringBuilder();
        @Override public void onOpen(WebSocket socket) { socket.request(1); }
        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence part, boolean last) {
            text.append(part);
            if (last) { messages.add(json.readTree(text.toString())); text.setLength(0); }
            socket.request(1); return null;
        }
        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) { closed.complete(code); return null; }
        @Override public void onError(WebSocket socket, Throwable error) { closed.completeExceptionally(error); }
        JsonNode next() throws Exception { return Objects.requireNonNull(messages.poll(10, TimeUnit.SECONDS), "Missing WebSocket response"); }
    }
}
