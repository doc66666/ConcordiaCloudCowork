package com.concordia.cloudcowork.core.workspace.service.impl;

import com.concordia.cloudcowork.core.workspace.exception.InvalidWorkspaceListRequestException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceVersionConflictException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.dto.CreateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.dto.UpdateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class WorkSpaceServiceImpl implements WorkSpaceService {

    private final WorkspaceMapper workspaceMapper;
    private final Clock clock;
    private final com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper outbox;
    private final ReferenceDataService references;

    public WorkSpaceServiceImpl(WorkspaceMapper workspaceMapper, Clock clock, ReferenceDataService references, com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper outbox) {
        this.workspaceMapper = workspaceMapper;
        this.clock = clock; this.outbox = outbox;
        this.references = references;
    }

    @Override
    @Transactional
    public Workspace createWorkspace(Long userId, CreateWorkspaceRequestDto createWorkspaceRequestDto) {
        Instant now = clock.instant();
        Workspace workspace = new Workspace();
        workspace.setName(createWorkspaceRequestDto.getName().strip());
        workspace.setDescription(normalizeDescription(createWorkspaceRequestDto.getDescription()));
        workspace.setSlug("w-" + UUID.randomUUID().toString().replace("-", ""));
        workspace.setOwnerUserId(userId);
        workspace.setStatus("ACTIVE");
        workspace.setPermissionVersion(1L);
        workspace.setCreatedAt(now);
        workspace.setUpdatedAt(now);
        workspace.setRowVersion(0L);

        requireOneRow(workspaceMapper.insertWorkspace(workspace), "workspace");
        if (workspace.getId() == null) {
            throw new IllegalStateException("Database did not return the workspace ID");
        }

        WorkspaceMember owner = new WorkspaceMember();
        owner.setWorkspaceId(workspace.getId());
        owner.setUserId(userId);
        owner.setRole("OWNER");
        owner.setStatus(WorkspaceMemberStatus.ACTIVE);
        owner.setPermissionVersion(1L);
        owner.setJoinedAt(now);
        owner.setCreatedAt(now);
        owner.setUpdatedAt(now);
        requireOneRow(workspaceMapper.insertMember(owner), "workspace owner");
        references.workspaceChanged(workspace.getId());
        references.memberChanged(workspace.getId(), userId);

        workspace.setCurrentUserRole("OWNER");
        return workspace;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Workspace> listWorkspaces(Long userId, int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0) {
            throw new InvalidWorkspaceListRequestException();
        }
        return workspaceMapper.findVisiblePage(userId, limit, offset);
    }

    @Override
    @Transactional(readOnly = true)
    public Workspace getWorkspace(Long userId, Long workspaceId) {
        return references.findVisibleWorkspace(workspaceId, userId)
                .orElseThrow(WorkspaceNotFoundException::new);
    }

    @Override
    @Transactional
    public Workspace updateWorkspace(
            Long userId, Long workspaceId, UpdateWorkspaceRequestDto updateRequestDto) {
        Workspace workspace = getWorkspace(userId, workspaceId);
        if (!"OWNER".equals(workspace.getCurrentUserRole())
                && !"ADMIN".equals(workspace.getCurrentUserRole())) {
            throw new WorkspaceForbiddenException();
        }
        if (!workspace.getRowVersion().equals(updateRequestDto.getRowVersion())) {
            throw new WorkspaceVersionConflictException();
        }

        String name = updateRequestDto.getName().strip();
        String description = normalizeDescription(updateRequestDto.getDescription());
        Instant now = clock.instant();
        int updated = workspaceMapper.updateWorkspace(
                workspaceId, userId, name, description, updateRequestDto.getRowVersion(), now);
        if (updated != 1) {
            throw new WorkspaceVersionConflictException();
        }

        workspace.setName(name);
        workspace.setDescription(description);
        workspace.setUpdatedAt(now);
        workspace.setRowVersion(workspace.getRowVersion() + 1);
        references.workspaceChanged(workspaceId);
        return workspace;
    }

    @Override
    @Transactional(readOnly = true)
    public Workspace requireEditableWorkspace(Long userId, Long workspaceId) {
        // findVisibleById 同时检查用户、空间、成员均为 ACTIVE；不可见统一返回 404。
        Workspace workspace = getWorkspace(userId, workspaceId);
        String role = workspace.getCurrentUserRole();
        if (!"OWNER".equals(role) && !"ADMIN".equals(role) && !"EDITOR".equals(role)) {
            throw new WorkspaceForbiddenException();
        }
        return workspace;
    }

    @Override
    @Transactional
    public boolean archiveWorkspace(Long userId, Long workspaceId) {
        Workspace workspace = getWorkspace(userId, workspaceId);
        if (!"OWNER".equals(workspace.getCurrentUserRole())
                || !userId.equals(workspace.getOwnerUserId())) {
            throw new WorkspaceForbiddenException();
        }
        int archived = workspaceMapper.archiveWorkspace(workspaceId, userId, clock.instant());
        if (archived != 1) {
            throw new WorkspaceNotFoundException();
        }
        var event = new com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent();
        event.setEventId(UUID.randomUUID());
        event.setEventType(com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType.WORKSPACE_ARCHIVED);
        event.setWorkspaceId(workspaceId);
        event.setWorkspacePermissionVersion(workspaceMapper.findPermissionVersion(workspaceId));
        event.setCreatedAt(clock.instant());
        requireOneRow(outbox.insert(event), "workspace archive event");
        references.workspaceChanged(workspaceId);
        return true;
    }

    private String normalizeDescription(String description) {
        if (description == null || description.isBlank()) {
            return null;
        }
        return description.strip();
    }

    private void requireOneRow(int inserted, String table) {
        if (inserted != 1) {
            throw new IllegalStateException("Expected one " + table + " row, inserted " + inserted);
        }
    }
}
