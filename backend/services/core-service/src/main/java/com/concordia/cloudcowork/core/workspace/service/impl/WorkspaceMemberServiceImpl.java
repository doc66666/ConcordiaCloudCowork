package com.concordia.cloudcowork.core.workspace.service.impl;

import com.concordia.cloudcowork.core.workspace.exception.InvalidMemberListRequestException;
import com.concordia.cloudcowork.core.workspace.exception.InvalidMemberRoleException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceMemberConflictException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceMemberNotFoundException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import com.concordia.cloudcowork.core.workspace.service.WorkspaceMemberService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import java.util.UUID;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

@Service
public class WorkspaceMemberServiceImpl implements WorkspaceMemberService {
    private final WorkspaceMemberMapper memberMapper;
    private final WorkspaceMapper workspaceMapper;
    private final Clock clock;
    private final ReferenceDataService references;
    private final PermissionOutboxMapper outbox;

    public WorkspaceMemberServiceImpl(
            WorkspaceMemberMapper memberMapper,
            WorkspaceMapper workspaceMapper,
            Clock clock, ReferenceDataService references, PermissionOutboxMapper outbox) {
        this.memberMapper = memberMapper;
        this.workspaceMapper = workspaceMapper;
        this.clock = clock;
        this.references = references;
        this.outbox = outbox;
    }

    @Override
    @Transactional(readOnly = true)
    public List<WorkspaceMember> listMembers(Long actorUserId, Long workspaceId, int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) {
            throw new InvalidMemberListRequestException();
        }
        requireVisibleWorkspace(actorUserId, workspaceId);
        return memberMapper.findPage(workspaceId, limit, offset);
    }

    @Override
    @Transactional(readOnly = true)
    public WorkspaceMember getMember(Long actorUserId, Long workspaceId, Long targetUserId) {
        requireVisibleWorkspace(actorUserId, workspaceId);
        WorkspaceMember member = references.findMember(workspaceId, targetUserId)
                .orElseThrow(WorkspaceMemberNotFoundException::new);
        if (member.getStatus() == WorkspaceMemberStatus.LEFT) {
            throw new WorkspaceMemberNotFoundException();
        }
        return member;
    }

    @Override
    @Transactional
    public WorkspaceMember updateRole(
            Long actorUserId, Long workspaceId, Long targetUserId, String newRole) {
        validateRole(newRole);
        Workspace actorWorkspace = lockForManagement(actorUserId, workspaceId);
        WorkspaceMember target = findTarget(actorWorkspace.getId(), targetUserId);
        if (target.getStatus() == WorkspaceMemberStatus.LEFT) {
            throw new WorkspaceMemberNotFoundException();
        }
        requireManageableTarget(actorWorkspace, target, newRole);
        if (target.getRole().equals(newRole)) {
            return target;
        }

        Instant now = clock.instant();
        if (memberMapper.updateRole(
                workspaceId, actorUserId, targetUserId, target.getRole(), newRole, now) != 1) {
            throw new WorkspaceMemberConflictException();
        }
        bumpWorkspacePermissionVersion(workspaceId, now);
        recordPermissionEvent(workspaceId, targetUserId, PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED, now);
        references.memberChanged(workspaceId, targetUserId);
        target.setRole(newRole);
        target.setPermissionVersion(target.getPermissionVersion() + 1);
        target.setUpdatedAt(now);
        return target;
    }

    @Override
    @Transactional
    public boolean removeMember(Long actorUserId, Long workspaceId, Long targetUserId) {
        Workspace actorWorkspace = lockForManagement(actorUserId, workspaceId);
        WorkspaceMember target = findTarget(actorWorkspace.getId(), targetUserId);
        requireManageableTarget(actorWorkspace, target, null);
        if (target.getStatus() == WorkspaceMemberStatus.LEFT) {
            return true;
        }

        Instant now = clock.instant();
        if (memberMapper.markLeft(
                workspaceId, actorUserId, targetUserId, target.getRole(), now) != 1) {
            throw new WorkspaceMemberConflictException();
        }
        bumpWorkspacePermissionVersion(workspaceId, now);
        recordPermissionEvent(workspaceId, targetUserId, PermissionEventType.WORKSPACE_MEMBER_REMOVED, now);
        references.memberChanged(workspaceId, targetUserId);
        // TODO(chat-service): after commit, remove the user from the workspace group chat.
        return true;
    }

    private void recordPermissionEvent(Long workspaceId, Long userId, PermissionEventType type, Instant now) {
        // The caller holds the workspace row lock. Read the updated database version,
        // not the member version or an independently guessed counter.
        Long version = workspaceMapper.findPermissionVersion(workspaceId);
        if (version == null || version <= 0) throw new WorkspaceMemberConflictException();
        PermissionOutboxEvent event = new PermissionOutboxEvent();
        event.setEventId(UUID.randomUUID());
        event.setEventType(type);
        event.setWorkspaceId(workspaceId);
        event.setUserId(userId);
        event.setWorkspacePermissionVersion(version);
        event.setCreatedAt(now);
        if (outbox.insert(event) != 1) {
            throw new IllegalStateException("Permission event could not be recorded");
        }
    }

    private Workspace requireVisibleWorkspace(Long actorUserId, Long workspaceId) {
        return references.findVisibleWorkspace(workspaceId, actorUserId)
                .orElseThrow(WorkspaceNotFoundException::new);
    }

    private Workspace lockForManagement(Long actorUserId, Long workspaceId) {
        Workspace workspace = requireManager(actorUserId, workspaceId);
        workspaceMapper.lockActiveWorkspace(workspaceId)
                .orElseThrow(WorkspaceNotFoundException::new);
        // Re-read the actor's current role after acquiring the workspace row lock.
        return requireManager(actorUserId, workspaceId);
    }

    private Workspace requireManager(Long actorUserId, Long workspaceId) {
        Workspace workspace = requireVisibleWorkspace(actorUserId, workspaceId);
        if (!"OWNER".equals(workspace.getCurrentUserRole())
                && !"ADMIN".equals(workspace.getCurrentUserRole())) {
            throw new WorkspaceForbiddenException();
        }
        return workspace;
    }

    private WorkspaceMember findTarget(Long workspaceId, Long targetUserId) {
        return references.findMember(workspaceId, targetUserId)
                .orElseThrow(WorkspaceMemberNotFoundException::new);
    }

    private void requireManageableTarget(
            Workspace actorWorkspace, WorkspaceMember target, String newRole) {
        Long targetUserId = target.getUserId();
        if (Objects.equals(actorWorkspace.getOwnerUserId(), targetUserId)
                || "OWNER".equals(target.getRole())) {
            throw new WorkspaceForbiddenException();
        }
        if ("ADMIN".equals(actorWorkspace.getCurrentUserRole())
                && ("ADMIN".equals(target.getRole()) || "ADMIN".equals(newRole))) {
            throw new WorkspaceForbiddenException();
        }
    }

    private void validateRole(String role) {
        if (!"ADMIN".equals(role) && !"EDITOR".equals(role) && !"VIEWER".equals(role)) {
            throw new InvalidMemberRoleException();
        }
    }

    private void bumpWorkspacePermissionVersion(Long workspaceId, Instant now) {
        if (workspaceMapper.bumpPermissionVersion(workspaceId, now) != 1) {
            throw new WorkspaceMemberConflictException();
        }
        references.workspaceChanged(workspaceId);
    }
}
