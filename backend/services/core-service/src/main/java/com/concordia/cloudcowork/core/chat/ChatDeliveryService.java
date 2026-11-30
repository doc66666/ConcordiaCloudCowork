package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;

public interface ChatDeliveryService {
    void invitationCreated(WorkspaceInvitation invitation, String workspaceName);
    void recoveryCompleted(Long documentId, RecoveryNotificationDto notification);
}
