package com.concordia.cloudcowork.collaborationservice.config;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.handler.WsTicketHandshakeHandler;
import com.concordia.cloudcowork.collaborationservice.service.WsTicketService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSessionService;
import com.concordia.cloudcowork.collaborationservice.service.ConnectionRegistryService;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeBinaryCodec;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.util.Set;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

public class RealtimeChannelInitializer
        extends ChannelInitializer<SocketChannel> {
    private final WsTicketService tickets;
    private final EventExecutorGroup authWorkers;
    private final Set<String> origins;
    private final DocumentSessionService sessions;
    private final RealtimeMessageCodec codec;
    private final ConnectionRegistryService connections;
    private final int permissionCheckIntervalSeconds;
    private com.concordia.cloudcowork.collaborationservice.service.DocumentRealtimeService content;
    private com.concordia.cloudcowork.collaborationservice.service.DocumentPresenceService presence;
    private long heartbeatTimeoutMs = 30000;
    public RealtimeChannelInitializer withPresenceService(com.concordia.cloudcowork.collaborationservice.service.DocumentPresenceService presence) {
        this.presence = presence; return this;
    }
    public RealtimeChannelInitializer withHeartbeatTimeout(long timeoutMs) { this.heartbeatTimeoutMs=timeoutMs; return this; }
    public RealtimeChannelInitializer withContentService(com.concordia.cloudcowork.collaborationservice.service.DocumentRealtimeService content) {
        this.content=content; return this;
    }

    public RealtimeChannelInitializer(WsTicketService tickets, EventExecutorGroup authWorkers, Set<String> origins,
            DocumentSessionService sessions, RealtimeMessageCodec codec, ConnectionRegistryService connections,
            int permissionCheckIntervalSeconds) {
        this.tickets = tickets;
        this.authWorkers = authWorkers;
        this.origins = origins;
        this.sessions = sessions;
        this.codec = codec;
        this.connections = connections;
        this.permissionCheckIntervalSeconds = permissionCheckIntervalSeconds;
    }

    @Override
    protected void initChannel(SocketChannel channel) {

        ChannelPipeline pipeline = channel.pipeline();
        pipeline.addLast("handshakeDeadline", new ReadTimeoutHandler(10));

        pipeline.addLast(new HttpServerCodec());

        pipeline.addLast(new HttpObjectAggregator(8 * 1024));
        // 同步 Redis 调用在独立线程执行，不占用连接的 I/O 线程。
        pipeline.addLast(authWorkers, "ticketAuth", new WsTicketHandshakeHandler(tickets, origins));

        WebSocketServerProtocolConfig config =
                WebSocketServerProtocolConfig.newBuilder()
                        .websocketPath("/realtime")
                        .maxFramePayloadLength(RealtimeBinaryCodec.MAX_FRAME_BYTES)
                        // RealtimeTextHandler owns both directions of the closing handshake.
                        // Avoid echoing a second Close when the peer acknowledges our Close.
                        .handleCloseFrames(false)
                        .build();

        pipeline.addLast(new WebSocketServerProtocolHandler(config));

        // 碎片聚合后的消息也使用同一上限；文本控制帧仍由 Handler 限制为 32 KiB。
        pipeline.addLast(new WebSocketFrameAggregator(RealtimeBinaryCodec.MAX_FRAME_BYTES));

        pipeline.addLast(new RealtimeTextHandler(sessions, codec, authWorkers, connections, permissionCheckIntervalSeconds)
                .withContentService(content).withPresenceService(presence).withHeartbeatTimeout(heartbeatTimeoutMs));
    }
}
