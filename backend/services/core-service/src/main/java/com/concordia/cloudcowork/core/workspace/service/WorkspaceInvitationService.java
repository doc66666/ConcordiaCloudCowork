package com.concordia.cloudcowork.core.workspace.service;

import com.concordia.cloudcowork.core.workspace.model.dto.CreateInvitationRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;

import java.util.UUID;

public interface WorkspaceInvitationService {
    WorkspaceInvitation getInvitation(Long userId, UUID invitationId);
    boolean declineInvitation(Long userId, UUID invitationId);
    WorkspaceInvitation createInvitation(
            Long userId, Long workspaceId, CreateInvitationRequestDto request);

    boolean revokeInvitation(Long userId, Long workspaceId, UUID invitationId);

    boolean acceptInvitation(Long userId, UUID invitationId);
}
