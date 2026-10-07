package com.concordia.cloudcowork.collaborationservice.handler;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.*;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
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

public class RealtimeTextHandler
        extends SimpleChannelInboundHandler<WebSocketFrame> {
    private final DocumentSessionService sessions;
    private final RealtimeMessageCodec codec;
    private final EventExecutorGroup authWorkers;
    private final ConnectionRegistryService connections;
    private final int permissionCheckIntervalSeconds;
    // 以下状态每条连接各一份，且只由该连接的 EventLoop 修改；Handler 不能 @Sharable。
    private boolean joining;
    private boolean upgraded;
    private boolean closing;
    private int malformedMessages;
    private DocumentAccessDto joinedAccess;
    private ScheduledFuture<?> joinDeadline;
    private ScheduledFuture<?> permissionCheck;
    private ScheduledFuture<?> permissionCheckDeadline;

    public RealtimeTextHandler(DocumentSessionService sessions, RealtimeMessageCodec codec,
            EventExecutorGroup authWorkers, ConnectionRegistryService connections, int permissionCheckIntervalSeconds) {
        if (permissionCheckIntervalSeconds <= 0) throw new IllegalArgumentException("Permission check interval must be positive");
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
            send(ctx, "HELLO", null, Map.of("connectionId", UUID.randomUUID().toString(),
                    "userId", identity.getUserId().toString(),
                    "ticketDocumentId", identity.getDocumentId().toString(),
                    "serverTime", Instant.now().toString(), "joinTimeoutMs", 5000,
                    "maxControlFrameBytes", RealtimeMessageCodec.MAX_CONTROL_BYTES,
                    "features", java.util.List.of("document-session")));
        }
        super.userEventTriggered(ctx, event);
    }

    @Override
    protected void channelRead0(
            ChannelHandlerContext ctx,
            WebSocketFrame message) {
        if (closing) return;
        if (ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get() == null) {
            error(ctx, null, RealtimeErrorCode.AUTH_REQUIRED, "Authenticated connection is required");
            return;
        }
        if (!(message instanceof TextWebSocketFrame text)) {
            error(ctx, null, RealtimeErrorCode.INVALID_BINARY_KIND, "Binary document updates are not implemented");
            return;
        }
        if (message.content().readableBytes() > RealtimeMessageCodec.MAX_CONTROL_BYTES) {
            error(ctx, null, RealtimeErrorCode.CONTROL_FRAME_TOO_LARGE, "Control message is too large");
            return;
        }
        String requestId = null;
        try {
            JsonNode root = codec.decode(text.text());
            requestId = root.get("requestId").asText();
            switch (root.get("type").asText()) {
                case "JOIN" -> join(ctx, requestId, root.get("data"));
                case "PING" -> {
                    if (joinedAccess == null) throw new RealtimeRequestException(RealtimeErrorCode.JOIN_REQUIRED, "JOIN is required");
                    send(ctx, "PONG", requestId, Map.of());
                }
                case "LEAVE" -> {
                    if (joinedAccess == null) throw new RealtimeRequestException(RealtimeErrorCode.JOIN_REQUIRED, "JOIN is required");
                    if (!root.get("data").path("documentId").isString()
                            || !joinedAccess.getDocumentId().toString().equals(root.get("data").path("documentId").asText()))
                        throw new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, "Invalid LEAVE document");
                    removeParticipant(ctx);
                    send(ctx, "LEAVE_OK", requestId, Map.of());
                    close(ctx, 1000, "NORMAL_LEAVE");
                }
                default -> error(ctx, requestId, RealtimeErrorCode.UNSUPPORTED_MESSAGE_TYPE, "Unsupported message type");
            }
        } catch (RealtimeRequestException e) {
            error(ctx, requestId, e.getCode(), e.getMessage());
        } catch (RuntimeException e) {
            error(ctx, requestId, RealtimeErrorCode.INTERNAL_ERROR, "Realtime request failed");
        }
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
        if (joining) throw new RealtimeRequestException(RealtimeErrorCode.JOIN_IN_PROGRESS, "JOIN is already in progress");
        joining = true;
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
                            if (authorized.getPermissionVersion() < connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId())) {
                                revokeAccess(ctx);
                                return;
                            }
                            joinedAccess = authorized;
                            sessions.join(joinedAccess.getDocumentId(), ctx.channel());
                            cancelDeadline();
                            joined(ctx, requestId);
                            schedulePermissionCheck(ctx, true);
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
                "contentSyncReady", false));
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
                || code == RealtimeErrorCode.SERVER_OVERLOADED || code == RealtimeErrorCode.INTERNAL_ERROR;
        send(ctx, "ERROR", requestId, Map.of("code", code.name(), "message", message, "retryable", retryable));
        int closeCode = switch (code) {
            case AUTH_REQUIRED -> 4401;
            case DOCUMENT_NOT_ACCESSIBLE -> 4403;
            case PROTOCOL_VERSION_UNSUPPORTED -> 4406;
            case JOIN_TIMEOUT -> 4408;
            case AUTHORIZATION_UNAVAILABLE, SERVER_OVERLOADED -> 4503;
            case INTERNAL_ERROR -> 4500;
            case CONTROL_FRAME_TOO_LARGE, INVALID_BINARY_KIND -> 4400;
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
        ctx.executor().schedule(() -> { ctx.close(); }, 1, TimeUnit.SECONDS);
    }

    private void removeParticipant(ChannelHandlerContext ctx) {
        if (joinedAccess != null) {
            sessions.leave(joinedAccess.getDocumentId(), ctx.channel());
            joinedAccess = null;
        }
    }

    private void cancelDeadline() {
        if (joinDeadline != null) joinDeadline.cancel(false);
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

    /** 只影响旧授权连接；等待 JOIN 的连接会在验权结果返回时复核已记录的版本。 */
    public void applyPermissionChange(ChannelHandlerContext ctx, PermissionChangedEventDto event) {
        if (!ctx.executor().inEventLoop()) throw new IllegalStateException("Permission changes require the Channel EventLoop");
        if (closing || !ctx.channel().isActive()) return;
        var identity = ctx.channel().attr(WsTicketHandshakeHandler.IDENTITY).get();
        if (identity == null || !event.getWorkspaceId().equals(identity.getWorkspaceId())
                || !event.getUserId().equals(identity.getUserId())) return;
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
                            if (task.cause() instanceof RealtimeRequestException e) error(ctx, null, e.getCode(), e.getMessage());
                            else error(ctx, null, RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE, "Permission revalidation failed");
                            return;
                        }
                        var current = task.getNow();
                        long floor = connections.getChangeVersion(identity.getWorkspaceId(), identity.getUserId());
                        if (current.getPermissionVersion() < floor || !current.getRole().equals(joinedAccess.getRole())) {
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
