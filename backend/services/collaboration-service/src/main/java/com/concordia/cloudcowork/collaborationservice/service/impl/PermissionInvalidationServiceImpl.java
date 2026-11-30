package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType;
import com.concordia.cloudcowork.collaborationservice.service.ConnectionRegistryService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentDeletionService;
import com.concordia.cloudcowork.collaborationservice.service.PermissionInvalidationService;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

/**
 * 先记录版本，再把本机失效任务提交到各自的 EventLoop；不因已收到过就忽略重试。
 */
@Service
public class PermissionInvalidationServiceImpl implements PermissionInvalidationService {
    private final ConnectionRegistryService connections;
    @Autowired(required = false)
    private DocumentDeletionService documentDeletions;

    public PermissionInvalidationServiceImpl(ConnectionRegistryService connections) {
        this.connections = connections;
    }

    @Override
    public CompletableFuture<Void> invalidate(PermissionChangedEventDto event) {
        if (event.getEventType() == PermissionEventType.DOCUMENT_DELETED) {
            if (documentDeletions == null) {
                return CompletableFuture.failedFuture(new IllegalStateException("Document deletion requires the content profile"));
            }
            return documentDeletions.delete(event.getDocumentId());
        }
        List<Channel> channelList;
        if (event.getEventType() == PermissionEventType.LOGIN_SESSION_REVOKED) {
            connections.recordSessionRevoked(event.getSessionId());
            channelList = connections.findSessionConnections(event.getSessionId());
        } else if (event.getEventType() == PermissionEventType.WORKSPACE_ARCHIVED) {
            connections.recordWorkspaceVersion(event.getWorkspaceId(), event.getWorkspacePermissionVersion());
            channelList = connections.findWorkspaceConnections(event.getWorkspaceId());
        } else {
            connections.recordChangeVersion(event.getWorkspaceId(), event.getUserId(), event.getWorkspacePermissionVersion());
            channelList = connections.findConnections(event.getWorkspaceId(), event.getUserId());
        }
        // 没有连接返回已完成 Future；此方法不等待任务完成，也不返回消费 ACK。
        if (channelList.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>(channelList.size());
        for (Channel channel : channelList) {
            futures.add(revokeChannel(channel, event));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
    }

    private CompletableFuture<Void> revokeChannel(Channel channel, PermissionChangedEventDto event) {
        // 将 Netty 任务结果映射为 CompletableFuture；提交被拒绝也必须完成为异常。
        CompletableFuture<Void> completion = new CompletableFuture<>();
        try {
            // 在任务本身完成 Java Future，避免 EventLoop 关闭时 Netty 通知回调无法排队。
            channel.eventLoop().execute(() -> {
                try {
                    if (!channel.isActive()) {
                        completion.complete(null);
                        return;
                    }
                    ChannelHandlerContext ctx = channel.pipeline().context(RealtimeTextHandler.class);
                    if (ctx == null || ctx.isRemoved()) {
                        throw new IllegalStateException("Realtime handler is missing for channel " + channel.id());
                    }
                    RealtimeTextHandler handler = (RealtimeTextHandler) ctx.handler();
                    handler.applyPermissionChange(ctx, event);
                    completion.complete(null);
                } catch (Throwable failure) {
                    completion.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException e) {
            completion.completeExceptionally(e);
        }
        return completion;
    }
}
