package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;

@Service
public class ChatDeliveryServiceImpl implements ChatDeliveryService {
    private final ChatDeliveryMapper deliveries;
    private final ObjectMapper json;
    private final DocumentMapper documents;
    public ChatDeliveryServiceImpl(ChatDeliveryMapper deliveries, ObjectMapper json, DocumentMapper documents) {
        this.deliveries = deliveries;
        this.json = json;
        this.documents = documents;
    }

    @Override
    @Transactional
    public void recoveryCompleted(Long documentId, RecoveryNotificationDto notification) {
        // Core 确定空间归属；文档已删除则没有通知对象，确认后停止重试。
        var node = documents.findByNodeId(documentId).orElse(null);
        if (node == null) return;
        if (node.getType() != DocumentNodeType.DOCUMENT)
            throw new IllegalArgumentException("Recovery notification requires a document");
        String payload = json.writeValueAsString(Map.of(
                "eventId", notification.getRecoveryId().toString(), "type", "DOCUMENT_RECOVERY_COMPLETED",
                "recoveryId", notification.getRecoveryId().toString(),
                "documentId", documentId.toString(), "workspaceId", node.getWorkspaceId().toString(),
                "status", notification.getStatus()));
        // ACK 的边界是 Core durable outbox 提交，不是 Chat 已收到，更不是用户已读。
        if (deliveries.insertIdempotent(notification.getRecoveryId(), payload) != 1)
            throw new IllegalStateException("Recovery notification payload conflict");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void invitationCreated(WorkspaceInvitation invitation, String workspaceName) {
        UUID eventId = UUID.randomUUID();
        String payload = json.writeValueAsString(Map.of(
                "eventId", eventId.toString(), "type", "WORKSPACE_INVITATION_CREATED",
                "invitationId", invitation.getId().toString(),
                "senderId", invitation.getInvitedBy().toString(),
                "recipientId", invitation.getInviteeUserId().toString(),
                "workspaceId", invitation.getWorkspaceId().toString(),
                "workspaceName", workspaceName,
                "expiresAt", invitation.getExpiresAt().toString()));
        if (deliveries.insert(eventId, payload) != 1)
            throw new IllegalStateException("Could not enqueue invitation card");
    }
}
