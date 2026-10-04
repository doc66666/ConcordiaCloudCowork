package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeServerTest {
    @Test
    void actualWebSocketEchoAndShutdown() throws Exception {
        var authThread = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = new RealtimeServer(0, ticket -> {
            authThread.set(Thread.currentThread().getName());
            return new WsTicketDataDto();
        }, "http://localhost:5173");
        WebSocket socket = null;
        try (var client = HttpClient.newHttpClient()) {
            server.start();
            var channel = (Channel) ReflectionTestUtils.getField(server, "serverChannel");
            int port = ((InetSocketAddress) channel.localAddress()).getPort();
            var received = new CompletableFuture<String>();
            socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                    .header("Origin", "http://localhost:5173")
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/realtime?ticket=test"), new WebSocket.Listener() {
                        private final StringBuilder text = new StringBuilder();
                        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                            text.append(data);
                            if (last) received.complete(text.toString());
                            ws.request(1);
                            return null;
                        }
                        @Override public void onError(WebSocket ws, Throwable error) { received.completeExceptionally(error); }
                    }).get(5, TimeUnit.SECONDS);
            socket.sendText("hello", true).get(5, TimeUnit.SECONDS);
            assertEquals("服务器收到：hello", received.get(5, TimeUnit.SECONDS));
            assertTrue(authThread.get().startsWith("ticket-auth"), "Blocking auth must not run on an I/O thread");
            socket.abort();
            server.stop();
            assertFalse(channel.isOpen());
            assertTerminated(server);
        } finally {
            if (socket != null) socket.abort();
            server.stop();
        }
    }

    @Test
    void bindFailureAlsoReleasesBothEventLoopGroups() throws Exception {
        try (var occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var server = new RealtimeServer(occupied.getLocalPort(), ticket -> new WsTicketDataDto(), "http://localhost:5173");
            try {
                assertThrows(BindException.class, server::start);
                assertTerminated(server);
            } finally { server.stop(); }
        }
    }

    private static void assertTerminated(RealtimeServer server) {
        assertTrue(((EventLoopGroup) ReflectionTestUtils.getField(server, "acceptGroup")).isTerminated());
        assertTrue(((EventLoopGroup) ReflectionTestUtils.getField(server, "ioGroup")).isTerminated());
        assertTrue(((io.netty.util.concurrent.EventExecutorGroup) ReflectionTestUtils.getField(server, "authWorkers")).isTerminated());
    }
}
