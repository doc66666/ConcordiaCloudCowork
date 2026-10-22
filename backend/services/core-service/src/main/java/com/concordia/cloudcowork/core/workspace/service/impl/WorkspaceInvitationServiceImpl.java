package com.concordia.cloudcowork.core.workspace.service.impl;

import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.workspace.exception.*;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceInvitationMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.model.dto.CreateInvitationRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceInvitationStatus;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import com.concordia.cloudcowork.core.workspace.service.WorkspaceInvitationService;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.chat.ChatDeliveryService;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Service
public class WorkspaceInvitationServiceImpl implements WorkspaceInvitationService {
    private final WorkspaceInvitationMapper invitationMapper;
    private final WorkspaceMapper workspaceMapper;
    private final Clock clock;
    private final WorkspaceMemberMapper memberMapper;
    private final ReferenceDataService references;
    private final ChatDeliveryService chat;

    public WorkspaceInvitationServiceImpl(
            WorkspaceInvitationMapper invitationMapper,
            WorkspaceMapper workspaceMapper,
            Clock clock,
            WorkspaceMemberMapper memberMapper, ReferenceDataService references, ChatDeliveryService chat) {
        this.invitationMapper = invitationMapper;
        this.workspaceMapper = workspaceMapper;
        this.clock = clock;
        this.memberMapper = memberMapper;
        this.references = references;
        this.chat = chat;
    }

    @Override
    public WorkspaceInvitation getInvitation(Long userId, UUID invitationId) {
        WorkspaceInvitation invitation = invitationMapper.findByInvitationId(invitationId)
                .orElseThrow(InvitationNotFoundException::new);
        if (!Objects.equals(invitation.getInviteeUserId(), userId)
                && !Objects.equals(invitation.getInvitedBy(), userId)) throw new InvitationNotFoundException();
        if (invitation.getStatus() == WorkspaceInvitationStatus.PENDING
                && !clock.instant().isBefore(invitation.getExpiresAt()))
            invitation.setStatus(WorkspaceInvitationStatus.EXPIRED);
        return invitation;
    }

    @Override
    @Transactional
    public boolean declineInvitation(Long userId, UUID invitationId) {
        WorkspaceInvitation invitation = getInvitation(userId, invitationId);
        if (!Objects.equals(invitation.getInviteeUserId(), userId)) throw new InvitationNotFoundException();
        if (invitation.getStatus() == WorkspaceInvitationStatus.DECLINED) return true;
        if (invitation.getStatus() != WorkspaceInvitationStatus.PENDING) throw new InvitationUnavailableException();
        if (invitationMapper.declinePending(invitationId, userId, clock.instant()) == 1) return true;
        if (getInvitation(userId, invitationId).getStatus() == WorkspaceInvitationStatus.DECLINED) return true;
        throw new InvitationUnavailableException();
    }

    @Override
    @Transactional
    public WorkspaceInvitation createInvitation(
            Long userId, Long workspaceId, CreateInvitationRequestDto request) {
        Workspace manager = requireManager(userId, workspaceId);
        if ("ADMIN".equals(manager.getCurrentUserRole())
                && "ADMIN".equals(request.getRole())) {
            throw new WorkspaceForbiddenException();
        }

        Instant now = clock.instant();
        String email = request.getEmail().strip().toLowerCase(Locale.ROOT);
        User invitee = references.findUserByEmail(email)
                .filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(InviteeUnavailableException::new);
        Long inviteeUserId = invitee.getId();

        invitationMapper.expirePendingForInvitee(workspaceId, inviteeUserId, now);
        if (invitationMapper.hasBlockingMembershipForUser(workspaceId, inviteeUserId)) {
            throw new InvitationConflictException("This user already has a workspace membership");
        }

        WorkspaceInvitation invitation = new WorkspaceInvitation();
        invitation.setId(UUID.randomUUID());
        invitation.setWorkspaceId(workspaceId);
        invitation.setInviteeUserId(inviteeUserId);
        invitation.setRole(request.getRole());
        invitation.setStatus(WorkspaceInvitationStatus.PENDING);
        invitation.setInvitedBy(userId);
        invitation.setExpiresAt(now.plusSeconds(request.getExpiresInHours() * 3600L));
        invitation.setCreatedAt(now);
        invitation.setUpdatedAt(now);
        if (invitationMapper.insertInvitation(invitation) != 1) {
            requireManager(userId, workspaceId);
            throw new InvitationConflictException(
                "An invitation is already pending or the user is already a member");
        }
        // 同事务写入投递记录。Chat 未启动也不丢邀请，后台投递失败不会回滚已成功的邀请。
        chat.invitationCreated(invitation, manager.getName());
        return invitation;
    }

    @Override
    @Transactional
    public boolean revokeInvitation(Long userId, Long workspaceId, UUID invitationId) {
        requireManager(userId, workspaceId);
        WorkspaceInvitation invitation = invitationMapper.findById(workspaceId, invitationId)
                .orElseThrow(InvitationNotFoundException::new);

        if (invitation.getStatus() == WorkspaceInvitationStatus.REVOKED) {
            return true;
        }
        if (invitation.getStatus() != WorkspaceInvitationStatus.PENDING) {
            throw new InvitationConflictException("Only pending invitations can be revoked");
        }

        Instant now = clock.instant();
        if (!now.isBefore(invitation.getExpiresAt())) {
            throw new InvitationConflictException("Invitation has expired");
        }
        if (invitationMapper.revokePending(workspaceId, invitationId, userId, now) == 1) {
            return true;
        }

        requireManager(userId, workspaceId);
        WorkspaceInvitation current = invitationMapper.findById(workspaceId, invitationId)
                .orElseThrow(InvitationNotFoundException::new);
        if (current.getStatus() == WorkspaceInvitationStatus.REVOKED) {
            return true;
        }
        throw new InvitationConflictException("Invitation is no longer pending");
    }

    @Override
    @Transactional
    public boolean acceptInvitation(Long userId, UUID invitationId) {
        WorkspaceInvitation invitation = invitationMapper.findByInvitationId(invitationId)
                .orElseThrow(InvitationNotFoundException::new);
        if (!Objects.equals(invitation.getInviteeUserId(), userId)) {
            // An invitation ID alone must not reveal another user's invitation.
            throw new InvitationNotFoundException();
        }

        Long workspaceId = invitation.getWorkspaceId();
        if (invitation.getStatus() == WorkspaceInvitationStatus.ACCEPTED) {
            if (invitationMapper.hasActiveMembershipForUser(workspaceId, userId)) {
                return true;
            }
            throw new InvitationUnavailableException();
        }

        Instant now = clock.instant();
        if (invitation.getStatus() != WorkspaceInvitationStatus.PENDING
                || !now.isBefore(invitation.getExpiresAt())) {
            throw new InvitationUnavailableException();
        }

        workspaceMapper.lockActiveWorkspace(workspaceId)
                .orElseThrow(InvitationUnavailableException::new);

        // The conditional UPDATE is the concurrency gate: only one request can
        // move this invitation from PENDING to ACCEPTED.
        if (invitationMapper.acceptPending(invitationId, userId, now) != 1) {
            WorkspaceInvitation current = invitationMapper.findByInvitationId(invitationId)
                    .orElseThrow(InvitationNotFoundException::new);
            if (current.getStatus() == WorkspaceInvitationStatus.ACCEPTED
                    && invitationMapper.hasActiveMembershipForUser(workspaceId, userId)) {
                return true;
            }
            throw new InvitationUnavailableException();
        }

        WorkspaceMember existing = references.findMember(workspaceId, userId)
                .orElse(null);
        if (existing == null) {
            WorkspaceMember member = new WorkspaceMember();
            member.setWorkspaceId(workspaceId);
            member.setUserId(userId);
            member.setRole(invitation.getRole());
            member.setStatus(WorkspaceMemberStatus.ACTIVE);
            member.setPermissionVersion(1L);
            member.setJoinedAt(now);
            member.setCreatedAt(now);
            member.setUpdatedAt(now);
            if (workspaceMapper.insertMember(member) != 1) {
                throw new InvitationUnavailableException();
            }
        } else if (existing.getStatus() == WorkspaceMemberStatus.LEFT) {
            if (memberMapper.reactivateLeftMember(
                    workspaceId, userId, invitation.getRole(), now) != 1) {
                throw new InvitationUnavailableException();
            }
        } else {
            throw new InvitationUnavailableException();
        }
        if (workspaceMapper.bumpPermissionVersion(workspaceId, now) != 1) {
            throw new InvitationUnavailableException();
        }
        references.memberChanged(workspaceId, userId);
        references.workspaceChanged(workspaceId);
        // Chat 群聊直接以当前有效空间成员为准，无第二份群成员表需要同步。
        return true;
    }

    private Workspace requireManager(Long userId, Long workspaceId) {
        Workspace workspace = references.findVisibleWorkspace(workspaceId, userId)
                .orElseThrow(WorkspaceNotFoundException::new);
        if (!"OWNER".equals(workspace.getCurrentUserRole())
                && !"ADMIN".equals(workspace.getCurrentUserRole())) {
            throw new WorkspaceForbiddenException();
        }
        return workspace;
    }

}
