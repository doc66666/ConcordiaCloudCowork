package com.concordia.cloudcowork.collaborationservice.model.dto;

import com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType;

import java.time.Instant;
import java.util.UUID;

/** core 发出的六字段消息；不携带数据库投递状态，也不是当前权限的授权凭据。 */
public class PermissionChangedEventDto {
    private UUID eventId;
    private PermissionEventType eventType;
    private Long workspaceId;
    private Long userId;
    private Long workspacePermissionVersion;
    private Instant createdAt;

    public UUID getEventId() { return eventId; }
    public void setEventId(UUID eventId) { this.eventId = eventId; }

    public PermissionEventType getEventType() { return eventType; }
    public void setEventType(PermissionEventType eventType) { this.eventType = eventType; }

    public Long getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(Long workspaceId) { this.workspaceId = workspaceId; }

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }

    public Long getWorkspacePermissionVersion() { return workspacePermissionVersion; }
    public void setWorkspacePermissionVersion(Long workspacePermissionVersion) { this.workspacePermissionVersion = workspacePermissionVersion; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
