package com.concordia.cloudcowork.collaborationservice.server;

import com.concordia.cloudcowork.collaborationservice.config.RealtimeChannelInitializer;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;
import io.netty.util.concurrent.*;
import com.concordia.cloudcowork.collaborationservice.service.WsTicketService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSessionService;
import com.concordia.cloudcowork.collaborationservice.service.ConnectionRegistryService;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;

@Component
@Profile("realtime-dev")
public class RealtimeServer {
    private final int port;
    private final WsTicketService tickets;
    private final Set<String> origins;
    private final DocumentSessionService sessions;
    private final RealtimeMessageCodec codec;
    private final ConnectionRegistryService connections;
    @Value("${app.realtime.permission-check-interval-seconds:30}")
    private int permissionCheckIntervalSeconds = 30;
    @Value("${app.realtime.heartbeat-timeout-ms:30000}")
    private long heartbeatTimeoutMs = 30000;
    private EventExecutorGroup authWorkers;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.concordia.cloudcowork.collaborationservice.service.DocumentRealtimeService content;
    public void setContentService(com.concordia.cloudcowork.collaborationservice.service.DocumentRealtimeService content) { this.content=content; }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.concordia.cloudcowork.collaborationservice.service.DocumentPresenceService presence;
    public void setPresenceService(com.concordia.cloudcowork.collaborationservice.service.DocumentPresenceService presence) { this.presence=presence; }

    public RealtimeServer(@Value("${app.realtime.port:8082}") int port, WsTicketService tickets,
            @Value("${app.realtime.allowed-origins:http://127.0.0.1:5173,http://localhost:5173}") String origins,
            DocumentSessionService sessions, RealtimeMessageCodec codec, ConnectionRegistryService connections) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Realtime port must be between 0 and 65535");
        }
        this.port = port;
        this.tickets = tickets;
        this.sessions = sessions;
        this.codec = codec;
        this.connections = connections;
        this.origins = Arrays.stream(origins.split(",")).map(String::trim)
                .filter(s -> !s.isBlank()).collect(Collectors.toUnmodifiableSet());
    }

    private EventLoopGroup acceptGroup;
    private EventLoopGroup ioGroup;

    // 这是监听端口的 Channel，不是某一个浏览器的连接。
    private volatile Channel serverChannel;

    public boolean isListening() {
        Channel channel = serverChannel;
        return channel != null && channel.isActive();
    }

    @PostConstruct
    public void start() throws Exception {
        try {
            if (permissionCheckIntervalSeconds <= 0) throw new IllegalArgumentException("Permission check interval must be positive");
            if (heartbeatTimeoutMs < 1000 || heartbeatTimeoutMs > 120000) throw new IllegalArgumentException("Heartbeat timeout must be 1000..120000ms");
            acceptGroup = new MultiThreadIoEventLoopGroup(
                    1, NioIoHandler.newFactory());

            ioGroup = new MultiThreadIoEventLoopGroup(
                    2, NioIoHandler.newFactory());

            ServerBootstrap bootstrap = new ServerBootstrap();
            authWorkers = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("ticket-auth"),
                    64, RejectedExecutionHandlers.reject());

            bootstrap.group(acceptGroup, ioGroup);
            bootstrap.channel(NioServerSocketChannel.class);
            bootstrap.childHandler(new RealtimeChannelInitializer(tickets, authWorkers, origins, sessions, codec,
                    connections, permissionCheckIntervalSeconds).withContentService(content)
                    .withPresenceService(presence).withHeartbeatTimeout(heartbeatTimeoutMs));

            ChannelFuture bindFuture =
                    bootstrap.bind("127.0.0.1", port);

            serverChannel = bindFuture.channel();

            bindFuture.sync();

            System.out.println(
                    "Local realtime listener started at " + serverChannel.localAddress()
                            + "/realtime (document content enabled=" + (content != null) + ")");

        } catch (Exception e) {
            // sync() 可能原样抛出 BindException 等 checked exception，不能只捕获 RuntimeException。
            try {
                stop();
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw e;
        }
    }

    @PreDestroy
    public void stop() {
        // 即使某一步清理失败，后面的资源也必须尝试释放。
        try {
            // stop() 可能先在启动失败时调用，再由 Spring 销毁时调用；已关闭的不再提交任务。
            if (serverChannel != null && serverChannel.isOpen()) {
                serverChannel.close().syncUninterruptibly();
            }
        } finally {
            try {
                if (acceptGroup != null) {
                    acceptGroup.shutdownGracefully(
                            0, 5, TimeUnit.SECONDS
                    ).syncUninterruptibly();
                }
            } finally {
                try {
                    if (authWorkers != null) {
                        authWorkers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
                    }
                } finally {
                    if (ioGroup != null) {
                        ioGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
                    }
                }
            }
        }
    }
}
