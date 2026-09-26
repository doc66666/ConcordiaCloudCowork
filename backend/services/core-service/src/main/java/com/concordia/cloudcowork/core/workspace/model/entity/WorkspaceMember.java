package com.concordia.cloudcowork.core.workspace.model.entity;

import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;

import java.time.Instant;

/** Corresponds to core.workspace_member. */
public class WorkspaceMember {
    private Long id;
    private Long workspaceId;
    private Long userId;
    private String role;
    private WorkspaceMemberStatus status;
    /** Starts at 1; reserved for future per-member permission cache invalidation. */
    private Long permissionVersion;
    private Instant joinedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(Long workspaceId) { this.workspaceId = workspaceId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public WorkspaceMemberStatus getStatus() { return status; }
    public void setStatus(WorkspaceMemberStatus status) { this.status = status; }
    public Long getPermissionVersion() { return permissionVersion; }
    public void setPermissionVersion(Long permissionVersion) { this.permissionVersion = permissionVersion; }
    public Instant getJoinedAt() { return joinedAt; }
    public void setJoinedAt(Instant joinedAt) { this.joinedAt = joinedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
