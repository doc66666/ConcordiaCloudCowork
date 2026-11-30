package com.concordia.cloudcowork.collaborationservice.handler;

import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelFuture;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.*;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeBinaryCodec;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSessionService;
import com.concordia.cloudcowork.collaborationservice.service.ConnectionRegistryService;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.ScheduledFuture;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import com.concordia.cloudcowork.collaborationservice.service.DocumentRealtimeService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentPresenceService;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import java.util.Base64;
import java.util.Arrays;
import java.nio.ByteBuffer;

public class RealtimeTextHandler
        extends SimpleChannelInboundHandler<WebSocketFrame> {
    private final DocumentSessionService sessions;
    private final RealtimeMessageCodec codec;
    private final EventExecutorGroup authWorkers;
    private final ConnectionRegistryService connections;
    private final int permissionCheckIntervalSeconds;
    // 以下状态每条连接各一份，且只由该连接的 EventLoop 修改；Handler 不能 @Sharable。
    private boolean joining;
    private boolean recoveryAware;
    private boolean upgraded;
    private boolean closing;
    private int malformedMessages;
    private DocumentAccessDto joinedAccess;
    private ScheduledFuture<?> joinDeadline;
    private ScheduledFuture<?> permissionCheck;
    private ScheduledFuture<?> permissionCheckDeadline;
    private ScheduledFuture<?> contentDeadline;
    private DocumentRealtimeService content;
    private boolean contentInitialized, contentReady;
    private String contentGeneration;
    private long lastSent, lastApplied, syncTarget, progressDeadlineNanos;
    private int pendingUpdates;
    private final String connectionId = UUID.randomUUID().toString();
    private DocumentPresenceService presence;
    private boolean presenceRegistered;
    private long heartbeatTimeoutMs = 30000;
    private long lastInboundNanos = System.nanoTime();
    private long lastPresenceNanos;
    private ScheduledFuture<?> heartbeat;
    public RealtimeTextHandler withContentService(DocumentRealtimeService content) { this.content=content; return this; }
    public RealtimeTextHandler withPresenceService(DocumentPresenceService presence) { this.presence=presence; return this; }
    public RealtimeTextHandler withHeartbeatTimeout(long timeoutMs) { this.heartbeatTimeoutMs=timeoutMs; return this; }

    public RealtimeTextHandler(DocumentSessionService sessions, RealtimeMessageCodec codec,
                               EventExecutorGroup authWorkers, ConnectionRegistryService connections, int permissionCheckIntervalSeconds) {
        if (permissionCheckIntervalSeconds <= 0)
            throw new IllegalArgumentException("Permission check interval must be positive");
        this.sessions = sessions;
        this.codec = codec;
        this.authWorkers = authWorkers;
        this.connections = connections;
        this.permissionCheckIntervalSeconds = permissionCheckIntervalSeconds;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
            upgraded = true;
            ctx.pipeline().remove("handshakeDeadline");
            ctx.pipeline().remove("ticketAuth");
            var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
            if (identity == null) {
                error(ctx, null, RealtimeErrorCode.AUTH_REQUIRED, "Authenticated connection is required");
                return;
            }
            // 握手成功即注册，等待/正在 JOIN 的连接也进入本机索引。
            connections.register(identity.getWorkspaceId(), identity.getUserId(), ctx.channel());
            // 从升级成功开始计时，不因错误消息/PING/正在验权而重置。
            joinDeadline = ctx.executor().schedule(() -> error(ctx, null, RealtimeErrorCode.JOIN_TIMEOUT,
                    "JOIN must complete within five seconds"), 5, TimeUnit.SECONDS);
            lastInboundNanos = System.nanoTime();
            long checkMs = Math.max(100, heartbeatTimeoutMs / 3);
            heartbeat = ctx.executor().scheduleWithFixedDelay(() -> {
                if (!closing && System.nanoTime() - lastInboundNanos > TimeUnit.MILLISECONDS.toNanos(heartbeatTimeoutMs)) {
                    close(ctx, 4408, "HEARTBEAT_TIMEOUT");
                }
            }, checkMs, checkMs, TimeUnit.MILLISECONDS);
            send(ctx, "HELLO", null, Map.of("connectionId", connectionId,
                    "userId", identity.getUserId().toString(),
                    "ticketDocumentId", identity.getDocumentId().toString(),
                    "serverTime", Instant.now().toString(), "joinTimeoutMs", 5000,
                    "maxControlFrameBytes", RealtimeMessageCodec.MAX_CONTROL_BYTES,
                    "maxUpdateBytes", RealtimeBinaryCodec.MAX_UPDATE_BYTES,
                    "heartbeatIntervalMs", Math.max(100, heartbeatTimeoutMs / 3),
                    "heartbeatTimeoutMs", heartbeatTimeoutMs,
                    "features", content==null ? java.util.List.of("document-session")
                            : presence==null ? java.util.List.of("document-session","document-content")
                            : java.util.List.of("document-session","document-content","document-presence")));
        }
        super.userEventTriggered(ctx, event);
    }

    @Override
    protected void channelRead0(
            ChannelHandlerContext ctx,
            WebSocketFrame message) {
        if (message instanceof CloseWebSocketFrame closeFrame) {
            if (closing) { ctx.close(); return; } // acknowledgement, never echo a second Close
            closing = true;
            cancelDeadline(); cancelPermissionCheck(); removeParticipant(ctx);
            ctx.writeAndFlush(closeFrame.retain()).addListener(ChannelFutureListener.CLOSE);
            return;
        }
        if (closing) return;
        if (ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get() == null) {
            error(ctx, null, RealtimeErrorCode.AUTH_REQUIRED, "Authenticated connection is required");
            return;
        }
        String requestId = null;
        try {
            if (message instanceof BinaryWebSocketFrame binary) {
                handleClientUpdate(ctx, binary);
                lastInboundNanos = System.nanoTime();
                return;
            }
            if (!(message instanceof TextWebSocketFrame text)) {
                throw new RealtimeRequestException(RealtimeErrorCode.INVALID_BINARY_KIND,
                        "Expected a text control message or binary update");
            }
            if (message.content().readableBytes() > RealtimeMessageCodec.MAX_CONTROL_BYTES) {
                throw new RealtimeRequestException(RealtimeErrorCode.CONTROL_FRAME_TOO_LARGE,
                        "Control message is too large");
            }
            JsonNode root = codec.decode(text.text());
            requestId = root.get("requestId").asText();
            switch (root.get("type").asText()) {
                case "JOIN" -> join(ctx, requestId, root.get("data"));
                case "PING" -> {
                    if (joinedAccess == null)
                        throw new RealtimeRequestException(RealtimeErrorCode.JOIN_REQUIRED, "JOIN is required");
                    send(ctx, "PONG", requestId, Map.of());
                }
                case "APPLIED" -> applied(ctx,root.get("data"));
                case "PRESENCE_UPDATE" -> updatePresence(ctx, root.get("data"));
                case "LEAVE" -> {
                    if (joinedAccess == null)
                        throw new RealtimeRequestException(RealtimeErrorCode.JOIN_REQUIRED, "JOIN is required");
                    if (!root.get("data").path("documentId").isString()
                            || !joinedAccess.getDocumentId().toString().equals(root.get("data").path("documentId").asText()))
                        throw new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, "Invalid LEAVE document");
                    removeParticipant(ctx);
                    send(ctx, "LEAVE_OK", requestId, Map.of());
                    close(ctx, 1000, "NORMAL_LEAVE");
                }
                default ->
                        error(ctx, requestId, RealtimeErrorCode.UNSUPPORTED_MESSAGE_TYPE, "Unsupported message type");
            }
            lastInboundNanos = System.nanoTime();
        } catch (RealtimeRequestException e) {
            error(ctx, requestId, e.getCode(), e.getMessage());
        } catch (RuntimeException e) {
            error(ctx, requestId, RealtimeErrorCode.INTERNAL_ERROR, "Realtime request failed");
        }
    }

    /**
     * 编辑提交的本机权限检查，在二进制解析前调用。
     * 校验失败抛 RealtimeRequestException，由 Handler 的 error 方法发送 WS 错误。
     */
    private void validateUpdateAccess(ChannelHandlerContext ctx) {
        if (joinedAccess == null) {
            throw new RealtimeRequestException(RealtimeErrorCode.JOIN_REQUIRED, "JOIN is required");
        }
        WsTicketDataDto wsTicketDataDto = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (wsTicketDataDto == null) {
            throw new RealtimeRequestException(RealtimeErrorCode.AUTH_REQUIRED,
                    "Authenticated connection is required");
        }
        long changeVersion = connections.getChangeVersion(wsTicketDataDto.getWorkspaceId(), wsTicketDataDto.getUserId());
        // 撤权任务可能还在 EventLoop 队列中；收到版本变更后立即拒绝旧授权更新。
        if (connections.isSessionRevoked(wsTicketDataDto.getSessionId()) || joinedAccess.getPermissionVersion() < changeVersion) {
            throw new RealtimeRequestException(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,
                    "Workspace permission changed");
        }
        // 使用 JOIN / 定期复核得到的当前角色，不能使用 ticket 中签发时的角色。
        String role = joinedAccess.getRole();
        if (!("OWNER".equals(role)
                || "ADMIN".equals(role)
                || "EDITOR".equals(role))) {
            throw new RealtimeRequestException(
                    RealtimeErrorCode.READ_ONLY,
                    "Document is read-only");
        }
    }

    /** 二进制入口：先校验权限，再解析并检查帧中的身份绑定。 */
    private void handleClientUpdate(ChannelHandlerContext ctx, BinaryWebSocketFrame frame) {
        validateUpdateAccess(ctx);
        var update = RealtimeBinaryCodec.decodeClientUpdate(frame.content());
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (update.getDocumentId() != joinedAccess.getDocumentId()
                || !update.getClientInstanceId().equalsIgnoreCase(identity.getClientInstanceId())) {
            throw new RealtimeRequestException(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,
                    "Document update does not match the authenticated connection");
        }
        if (update.getOwnerEpoch() != 0) {
            throw new RealtimeRequestException(RealtimeErrorCode.INVALID_BINARY_HEADER,
                    "Document owner epochs are not supported yet");
        }
        if(content==null) throw new RealtimeRequestException(RealtimeErrorCode.UNSUPPORTED_MESSAGE_TYPE,"Document content is disabled");
        if(!contentReady) throw new RealtimeRequestException(RealtimeErrorCode.JOIN_IN_PROGRESS,"Wait for SYNC_READY before editing");
        update.setGeneration(contentGeneration);
        if(pendingUpdates>=4) throw new RealtimeRequestException(RealtimeErrorCode.SERVER_OVERLOADED,"Too many pending updates");
        long permissionVersion=joinedAccess.getPermissionVersion();
        pendingUpdates++;
        content.write(update.getPayload().length,()->{
            if(connections.isSessionRevoked(identity.getSessionId()) || permissionVersion<connections.getChangeVersion(identity.getWorkspaceId(),identity.getUserId()))
                throw new RealtimeRequestException(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,"Permission changed");
            return content.content().append(update);
        }).whenComplete((result,failure)->onLoop(ctx,()->{
            pendingUpdates--;
            if(closing || joinedAccess==null) return;
            if(failure!=null) { contentFailure(ctx,failure); return; }
            send(ctx,"UPDATE_RECEIVED",null,Map.of("clientSeq",Long.toString(update.getClientSeq()),
                    "serverSeq",Long.toString(result.getServerSeq()),"status",result.getStatus().name()));
        }));
    }

    private void join(ChannelHandlerContext ctx, String requestId, JsonNode data) {
        var request = codec.joinData(data);
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (joinedAccess != null && !joinedAccess.getDocumentId().toString().equals(request.getDocumentId())) {
            throw new RealtimeRequestException(RealtimeErrorCode.ONE_DOCUMENT_PER_CONNECTION, "One document per connection is allowed");
        }
        sessions.validateJoinBinding(identity, request);
        if (joinedAccess != null) {
            joined(ctx, requestId); // 同一连接重复 JOIN 幂等回复，不重复注册或触发同步。
            return;
        }
        if (joining)
            throw new RealtimeRequestException(RealtimeErrorCode.JOIN_IN_PROGRESS, "JOIN is already in progress");
        joining = true;
        recoveryAware = data.path("recoveryAware").asBoolean(false);
        try {
            // worker 只查询权限，不注册连接。注册和断线清理必须回到同一个 EventLoop。
            var task = authWorkers.submit(() -> sessions.authorizeJoin(identity, request));
            task.addListener(done -> {
                try {
                    ctx.executor().execute(() -> {
                        joining = false;
                        // 连接断开/超时后，晚到的 RPC 结果不得产生僵尸参与者。
                        if (!ctx.channel().isActive() || closing) return;
                        if (!task.isSuccess()) {
                            if (task.cause() instanceof RealtimeRequestException e)
                                error(ctx, requestId, e.getCode(), e.getMessage());
                            else error(ctx, requestId, RealtimeErrorCode.INTERNAL_ERROR, "Realtime request failed");
                            return;
                        }
                        try {
                            DocumentAccessDto authorized = task.getNow();
                            if (connections.isSessionRevoked(identity.getSessionId()) || authorized.getPermissionVersion() < connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId())) {
                                revokeAccess(ctx);
                                return;
                            }
                            joinedAccess = authorized;
                            sessions.join(joinedAccess.getDocumentId(), ctx.channel());
                            cancelDeadline();
                            joined(ctx, requestId);
                            schedulePermissionCheck(ctx, true);
                            if(content!=null) initializeContent(ctx);
                        } catch (RuntimeException e) {
                            error(ctx, requestId, RealtimeErrorCode.INTERNAL_ERROR, "Realtime request failed");
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                    // EventLoop 已停止，没有注册过连接，也没有待释放的帧。
                }
            });
        } catch (RejectedExecutionException e) {
            joining = false;
            error(ctx, requestId, RealtimeErrorCode.SERVER_OVERLOADED, "Realtime server is temporarily overloaded");
        }
    }

    private void joined(ChannelHandlerContext ctx, String requestId) {
        String mode = switch (joinedAccess.getRole()) {
            case "OWNER", "ADMIN" -> "MANAGE";
            case "EDITOR" -> "EDIT";
            default -> "VIEW";
        };
        send(ctx, "JOIN_ACCEPTED", requestId, Map.of("documentId", joinedAccess.getDocumentId().toString(),
                "accessMode", mode, "permissionVersion", joinedAccess.getPermissionVersion().toString(),
                "contentSyncReady", contentReady));
    }

    private void send(ChannelHandlerContext ctx, String type, String requestId, Object data) {
        if (closing) return;
        if (!ctx.channel().isWritable()) {
            close(ctx, 4429, "SLOW_CONSUMER");
            return;
        }
        ctx.writeAndFlush(new TextWebSocketFrame(codec.encode(type, requestId, data)))
                .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    }

    private void error(ChannelHandlerContext ctx, String requestId, RealtimeErrorCode code, String message) {
        if (closing) return;
        boolean retryable = code == RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE
                || code == RealtimeErrorCode.SERVER_OVERLOADED || code == RealtimeErrorCode.INTERNAL_ERROR
                || code == RealtimeErrorCode.PERSISTENCE_UNAVAILABLE || code == RealtimeErrorCode.RESYNC_REQUIRED
                || code == RealtimeErrorCode.RECOVERY_IN_PROGRESS;
        send(ctx, "ERROR", requestId, Map.of("code", code.name(), "message", message, "retryable", retryable));
        int closeCode = switch (code) {
            case AUTH_REQUIRED -> 4401;
            case DOCUMENT_NOT_ACCESSIBLE -> 4403;
            case PROTOCOL_VERSION_UNSUPPORTED -> 4406;
            case JOIN_TIMEOUT -> 4408;
            case AUTHORIZATION_UNAVAILABLE, SERVER_OVERLOADED, PERSISTENCE_UNAVAILABLE, RESYNC_REQUIRED, RECOVERY_IN_PROGRESS -> 4503;
            case IDEMPOTENCY_KEY_REUSED -> 4409;
            case INTERNAL_ERROR -> 4500;
            case CONTROL_FRAME_TOO_LARGE, INVALID_BINARY_HEADER, INVALID_BINARY_KIND -> 4400;
            case MALFORMED_CONTROL_FRAME -> ++malformedMessages >= 3 ? 4400 : 0;
            default -> 0;
        };
        if (closeCode != 0) close(ctx, closeCode, code.name());
    }

    private void close(ChannelHandlerContext ctx, int code, String reason) {
        if (closing) return;
        closing = true;
        cancelDeadline();
        cancelPermissionCheck();
        removeParticipant(ctx);
        // 升级后只发送 WS 帧：错误文本先发，Close 帧后发；绝不返回 HTTP 响应。
        ctx.writeAndFlush(new CloseWebSocketFrame(code, reason)).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        // 等客户端回复 Close；对端不配合或无法写出时，一秒后兜底关闭 TCP。
        ctx.executor().schedule(() -> {
            ctx.close();
        }, 1, TimeUnit.SECONDS);
    }

    private void removeParticipant(ChannelHandlerContext ctx) {
        if (joinedAccess != null) {
            if (presence != null && presenceRegistered) {
                presence.unregister(joinedAccess.getDocumentId(), connectionId);
                presenceRegistered = false;
            }
            if(content!=null) content.unregister(joinedAccess.getDocumentId(),ctx.channel());
            sessions.leave(joinedAccess.getDocumentId(), ctx.channel());
            joinedAccess = null;
            contentInitialized=false; contentReady=false;
        }
    }

    private void cancelDeadline() {
        if (joinDeadline != null) joinDeadline.cancel(false);
        if (closing && contentDeadline != null) contentDeadline.cancel(false);
        if (closing && heartbeat != null) heartbeat.cancel(false);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        closing = true;
        cancelDeadline();
        cancelPermissionCheck();
        try {
            removeParticipant(ctx);
        } finally {
            try {
                var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
                if (identity != null) {
                    connections.unregisterConnection(identity.getWorkspaceId(), identity.getUserId(), ctx.channel());
                }
            } finally {
                super.channelInactive(ctx);
            }
        }
    }

    @Override
    public void exceptionCaught(
            ChannelHandlerContext ctx,
            Throwable cause) {

        // HTTP 握手尚未完成时不能发送 WebSocket 帧。
        if (!upgraded) ctx.close();
        else error(ctx, null, RealtimeErrorCode.INTERNAL_ERROR, "Realtime connection failed");
    }

    public void revokeAccess(ChannelHandlerContext ctx) {
        if (!ctx.executor().inEventLoop()) {
            throw new IllegalStateException(
                    "Permission revocation must run on the Channel EventLoop");
        }

        if (closing || !ctx.channel().isActive()) {
            return;
        }

        error(ctx, null,
                RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,
                "Workspace permission changed");
    }

    /**
     * 本机派送的最终 socket 出口，由广播服务在本连接 EventLoop 调用。
     * 历史/实时共用连续日志。快照未完成的连接不收日志；已经发送过的编号跳过。
     * Future 成功只表示 Netty 写操作成功，不是浏览器已经应用更新。
     */
    public ChannelFuture sendDocumentUpdate(ChannelHandlerContext ctx, long documentId, byte[] packet, String generation) {
        if (!ctx.executor().inEventLoop()) throw new IllegalStateException("Document delivery requires the Channel EventLoop");
        if (closing || !ctx.channel().isActive() || joinedAccess == null) return ctx.newSucceededFuture();
        if(content!=null && !contentInitialized) return ctx.newSucceededFuture();
        if(content!=null && !java.util.Objects.equals(contentGeneration,generation)) {
            error(ctx,null,RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed");
            return ctx.newSucceededFuture();
        }
        long sequence=ByteBuffer.wrap(packet).getLong(24);
        if(content!=null && sequence<=lastSent) return ctx.newSucceededFuture();
        // 新加入触发本机游标回退前，在途旧批次可能比它需要的编号更大；等回退补齐。
        if(content!=null && sequence!=lastSent+1) return ctx.newSucceededFuture();
        if (!joinedAccess.getDocumentId().equals(documentId)) {
            return ctx.newFailedFuture(new IllegalArgumentException("Document delivery target does not match"));
        }
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (identity == null) {
            error(ctx, null, RealtimeErrorCode.AUTH_REQUIRED, "Authenticated connection is required");
            return ctx.newSucceededFuture();
        }
        if (connections.isSessionRevoked(identity.getSessionId()) || joinedAccess.getPermissionVersion() < connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId())) {
            revokeAccess(ctx);
            return ctx.newSucceededFuture();
        }
        if (!ctx.channel().isWritable()) {
            close(ctx, 4429, "SLOW_CONSUMER");
            return ctx.newSucceededFuture();
        }
        // 每条连接创建自己的 ByteBuf/帧包装；只读共享已编码字节，不复用同一个引用计数帧。
        // VIEWER 可以接收更新，不使用仅允许编辑角色的 validateUpdateAccess。
        if(content!=null) {
            if(lastSent==lastApplied) progressDeadlineNanos=System.nanoTime();
            lastSent=sequence;
        }
        return ctx.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(packet).asReadOnly()))
                .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    }

    private void initializeContent(ChannelHandlerContext ctx) {
        contentDeadline=ctx.executor().schedule(()->error(ctx,null,RealtimeErrorCode.RESYNC_REQUIRED,"Content synchronization timed out"),30,TimeUnit.SECONDS);
        long id=joinedAccess.getDocumentId();
        content.work(()->{
            var snapshot=content.content().initialize(id);
            long head=content.content().head(id);
            return Map.entry(snapshot,head);
        }).whenComplete((result,failure)->onLoop(ctx,()->{
            if(closing || joinedAccess==null) return;
            if(failure!=null) { contentFailure(ctx,failure); return; }
            syncTarget=result.getValue();
            var snapshot=result.getKey();
            if (!"0".equals(snapshot.getRecoveryId()) && !recoveryAware) {
                error(ctx,null,RealtimeErrorCode.PROTOCOL_VERSION_UNSUPPORTED,
                        "This document was recovered; refresh the application before editing");
                return;
            }
            contentGeneration=snapshot.getGeneration();
            send(ctx,"SNAPSHOT_BEGIN",null,Map.of("serverSeq",Long.toString(snapshot.getServerSeq()),
                    "bytes",snapshot.getPayload().length,"recoveryId",snapshot.getRecoveryId()));
            sendSnapshotChunk(ctx,snapshot,0);
        }));
    }
    private void sendSnapshotChunk(ChannelHandlerContext ctx,DocumentSnapshot snapshot,int offset) {
        if(closing || joinedAccess==null) return;
        if(!ctx.channel().isWritable()) { close(ctx,4429,"SLOW_CONSUMER"); return; }
        byte[] bytes=snapshot.getPayload();
        if(offset==bytes.length) {
            send(ctx,"SNAPSHOT_END",null,Map.of("serverSeq",Long.toString(snapshot.getServerSeq())));
            lastSent=snapshot.getServerSeq(); lastApplied=0;
            progressDeadlineNanos=System.nanoTime(); contentInitialized=true;
            content.register(joinedAccess.getDocumentId(),lastSent,contentGeneration,ctx.channel());
            return;
        }
        int end=Math.min(offset+12*1024,bytes.length);
        var data=Map.of("offset",offset,"payload",Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes,offset,end)));
        ctx.writeAndFlush(new TextWebSocketFrame(codec.encode("SNAPSHOT_CHUNK",null,data))).addListener(done->{
            if(done.isSuccess()) ctx.executor().execute(()->sendSnapshotChunk(ctx,snapshot,end));
            else ctx.close();
        });
    }
    private void applied(ChannelHandlerContext ctx,JsonNode data) {
        if(!contentInitialized || !data.path("serverSeq").isString())
            throw new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME,"Invalid application progress");
        long sequence;
        try { sequence=Long.parseLong(data.path("serverSeq").asText()); }
        catch(NumberFormatException e) { throw new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME,"Invalid application progress"); }
        if(sequence<lastApplied || sequence>lastSent) throw new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME,"Invalid application progress");
        if(sequence>lastApplied) { lastApplied=sequence; progressDeadlineNanos=System.nanoTime(); }
        if(!contentReady && lastApplied>=syncTarget) {
            contentReady=true;
            if(contentDeadline!=null) contentDeadline.cancel(false);
            send(ctx,"SYNC_READY",null,Map.of("serverSeq",Long.toString(lastApplied)));
            if (presence != null && !closing) {
                presence.register(joinedAccess.getDocumentId(), contentGeneration, connectionId,
                        ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get(), ctx.channel());
                presenceRegistered = true;
            }
        }
    }

    private void updatePresence(ChannelHandlerContext ctx, JsonNode data) {
        if (presence == null) throw new RealtimeRequestException(RealtimeErrorCode.UNSUPPORTED_MESSAGE_TYPE, "Presence is disabled");
        if (!contentReady || joinedAccess == null || !presenceRegistered)
            throw new RealtimeRequestException(RealtimeErrorCode.JOIN_REQUIRED, "Wait for SYNC_READY");
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (connections.isSessionRevoked(identity.getSessionId()) || joinedAccess.getPermissionVersion() < connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId())) {
            revokeAccess(ctx); return;
        }
        // 只接收两段位置数据；客户端不能声明 userId、颜色、权限或替别人设置状态。
        if (data.size() != 2 || !data.has("anchor") || !data.has("head")) throw invalidPresence();
        String anchor = relativePosition(data.get("anchor")), head = relativePosition(data.get("head"));
        if ((anchor == null) != (head == null)) throw invalidPresence();
        long now = System.nanoTime();
        if (lastPresenceNanos != 0 && now - lastPresenceNanos < TimeUnit.MILLISECONDS.toNanos(100)) return;
        lastPresenceNanos = now;
        presence.update(joinedAccess.getDocumentId(), connectionId, anchor, head);
    }
    private static String relativePosition(JsonNode value) {
        if (value.isNull()) return null;
        if (!value.isString() || value.asText().isEmpty() || value.asText().length() > 256) throw invalidPresence();
        String encoded = value.asText();
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            if (decoded.length == 0 || !Base64.getEncoder().encodeToString(decoded).equals(encoded)) throw invalidPresence();
        } catch (IllegalArgumentException error) { throw invalidPresence(); }
        return encoded;
    }
    private static RealtimeRequestException invalidPresence() {
        return new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, "Invalid presence selection");
    }
    public void presenceSnapshot(ChannelHandlerContext ctx, long id, String generation, Map<String, Object> snapshot) {
        if (!ctx.executor().inEventLoop()) throw new IllegalStateException("Presence delivery requires EventLoop");
        if (closing || !contentReady || joinedAccess == null || !joinedAccess.getDocumentId().equals(id)
                || !java.util.Objects.equals(contentGeneration, generation) || !ctx.channel().isWritable()) return;
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (connections.isSessionRevoked(identity.getSessionId()) || joinedAccess.getPermissionVersion() < connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId())) {
            revokeAccess(ctx); return;
        }
        send(ctx, "PRESENCE_SNAPSHOT", null, snapshot);
    }
    public void contentProgress(ChannelHandlerContext ctx,long head,long archived,String generation) {
        if(closing || !contentInitialized) return;
        if(!java.util.Objects.equals(contentGeneration,generation)) { error(ctx,null,RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed"); return; }
        // 本轮开始采样 head 后，XREAD 可能又读到新追加的更新；不能把旧采样值当成日志倒退。
        long knownHead=Math.max(Math.max(head,lastSent),archived);
        send(ctx,"PROGRESS",null,Map.of("head",Long.toString(knownHead),"archivedSeq",Long.toString(archived)));
        if(lastSent>lastApplied && System.nanoTime()-progressDeadlineNanos>TimeUnit.SECONDS.toNanos(15))
            error(ctx,null,RealtimeErrorCode.RESYNC_REQUIRED,"Client application progress stalled");
    }
    public void contentFailure(ChannelHandlerContext ctx,Throwable failure) {
        Throwable cause=DocumentRealtimeService.unwrap(failure);
        if(cause instanceof RealtimeRequestException e) error(ctx,null,e.getCode(),e.getMessage());
        else if(cause instanceof RejectedExecutionException)
            error(ctx,null,RealtimeErrorCode.SERVER_OVERLOADED,"Document workers are temporarily busy");
        else error(ctx,null,RealtimeErrorCode.PERSISTENCE_UNAVAILABLE,"Document storage temporarily unavailable");
    }
    private void onLoop(ChannelHandlerContext ctx,Runnable action) {
        try { ctx.executor().execute(action); } catch(RejectedExecutionException e) { ctx.close(); }
    }

    /**
     * 只影响旧授权连接；等待 JOIN 的连接会在验权结果返回时复核已记录的版本。
     */
    public void applyPermissionChange(ChannelHandlerContext ctx, PermissionChangedEventDto event) {
        if (!ctx.executor().inEventLoop())
            throw new IllegalStateException("Permission changes require the Channel EventLoop");
        if (closing || !ctx.channel().isActive()) return;
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (identity == null) return;
        if (event.getEventType() == com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType.LOGIN_SESSION_REVOKED) {
            if (event.getSessionId().equals(identity.getSessionId())) revokeAccess(ctx);
            return;
        }
        if (!event.getWorkspaceId().equals(identity.getWorkspaceId())) return;
        if (event.getEventType() == com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType.WORKSPACE_ARCHIVED) {
            revokeAccess(ctx); return; // Also close sockets still waiting for JOIN.
        }
        if (!event.getUserId().equals(identity.getUserId())) return;
        if (joinedAccess == null) return;
        long requiredVersion = connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId());
        if (joinedAccess.getPermissionVersion() < requiredVersion) revokeAccess(ctx);
    }

    private void schedulePermissionCheck(ChannelHandlerContext ctx, boolean first) {
        if (closing || joinedAccess == null) return;
        long intervalMs = permissionCheckIntervalSeconds * 1000L;
        long delay = first ? ThreadLocalRandom.current().nextLong(intervalMs / 2, intervalMs + 1) : intervalMs;
        permissionCheck = ctx.executor().schedule(() -> checkPermission(ctx), delay, TimeUnit.MILLISECONDS);
    }

    private void checkPermission(ChannelHandlerContext ctx) {
        if (closing || joinedAccess == null || !ctx.channel().isActive()) return;
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        permissionCheckDeadline = ctx.executor().schedule(() -> error(ctx, null,
                RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE, "Permission revalidation timed out"), 5, TimeUnit.SECONDS);
        try {
            var task = authWorkers.submit(() -> sessions.revalidateAccess(identity));
            task.addListener(done -> {
                try {
                    ctx.executor().execute(() -> {
                        if (closing || joinedAccess == null || !ctx.channel().isActive()) return;
                        if (permissionCheckDeadline != null) permissionCheckDeadline.cancel(false);
                        if (!task.isSuccess()) {
                            if (task.cause() instanceof RealtimeRequestException e)
                                error(ctx, null, e.getCode(), e.getMessage());
                            else
                                error(ctx, null, RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE, "Permission revalidation failed");
                            return;
                        }
                        var current = task.getNow();
                        long floor = connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId());
                        if (connections.isSessionRevoked(identity.getSessionId()) || current.getPermissionVersion() < floor || !current.getRole().equals(joinedAccess.getRole())) {
                            revokeAccess(ctx);
                            return;
                        }
                        if (current.getPermissionVersion() < joinedAccess.getPermissionVersion()) {
                            error(ctx, null, RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE, "Permission version moved backwards");
                            return;
                        }
                        joinedAccess = current;
                        schedulePermissionCheck(ctx, false);
                    });
                } catch (RejectedExecutionException ignored) {
                    // EventLoop 已停止，断线清理负责释放索引和会话。
                }
            });
        } catch (RejectedExecutionException e) {
            error(ctx, null, RealtimeErrorCode.SERVER_OVERLOADED, "Permission revalidation is temporarily overloaded");
        }
    }

    private void cancelPermissionCheck() {
        if (permissionCheck != null) permissionCheck.cancel(false);
        if (permissionCheckDeadline != null) permissionCheckDeadline.cancel(false);
    }
}
