package com.concordia.cloudcowork.collaborationservice.model.dto;

import com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType;

import java.time.Instant;
import java.util.UUID;

/** Core 访问失效消息：成员变更带 user/version，文档删除带 documentId；不携带投递状态或授权凭据。 */
public class PermissionChangedEventDto {
    private UUID eventId;
    private String sessionId;
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    private PermissionEventType eventType;
    private Long workspaceId;
    private Long documentId;
    private Long userId;
    private Long workspacePermissionVersion;
    private Instant createdAt;

    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }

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
