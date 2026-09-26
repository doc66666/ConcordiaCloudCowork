package com.concordia.cloudcowork.core.workspace.model.entity;

import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceInvitationStatus;

import java.time.Instant;
import java.util.UUID;

/** A pending or completed invitation for an existing registered user. */
public class WorkspaceInvitation {
    private UUID id;
    private Long workspaceId;
    private Long inviteeUserId;
    private String role;
    private WorkspaceInvitationStatus status;
    private Long invitedBy;
    private Instant expiresAt;
    private Instant acceptedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public Long getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(Long workspaceId) { this.workspaceId = workspaceId; }
    public Long getInviteeUserId() { return inviteeUserId; }
    public void setInviteeUserId(Long inviteeUserId) { this.inviteeUserId = inviteeUserId; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public WorkspaceInvitationStatus getStatus() { return status; }
    public void setStatus(WorkspaceInvitationStatus status) { this.status = status; }
    public Long getInvitedBy() { return invitedBy; }
    public void setInvitedBy(Long invitedBy) { this.invitedBy = invitedBy; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Instant getAcceptedAt() { return acceptedAt; }
    public void setAcceptedAt(Instant acceptedAt) { this.acceptedAt = acceptedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
