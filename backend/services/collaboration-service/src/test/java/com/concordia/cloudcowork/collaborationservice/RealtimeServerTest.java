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
import static org.mockito.Mockito.*;
import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentAccessClient;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentSessionServiceImpl;
import com.concordia.cloudcowork.collaborationservice.service.impl.ConnectionRegistryServiceImpl;

class RealtimeServerTest {
    @Test
    void actualWebSocketHelloAndShutdown() throws Exception {
        var authThread = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = new RealtimeServer(0, ticket -> {
            authThread.set(Thread.currentThread().getName());
            return WsTicketServiceTest.data();
        }, "http://localhost:5173", new DocumentSessionServiceImpl(mock(CoreDocumentAccessClient.class)),
                new RealtimeMessageCodec(), new ConnectionRegistryServiceImpl());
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
            assertTrue(received.get(5, TimeUnit.SECONDS).contains("\"type\":\"HELLO\""));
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
            var server = new RealtimeServer(occupied.getLocalPort(), ticket -> WsTicketServiceTest.data(), "http://localhost:5173",
                    new DocumentSessionServiceImpl(mock(CoreDocumentAccessClient.class)), new RealtimeMessageCodec(),
                    new ConnectionRegistryServiceImpl());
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
