package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;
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
    public ChatDeliveryServiceImpl(ChatDeliveryMapper deliveries, ObjectMapper json) {
        this.deliveries = deliveries;
        this.json = json;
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
