package com.concordia.cloudcowork.core.shared.model.entity;

import java.time.Instant;
import java.util.UUID;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import com.concordia.cloudcowork.core.shared.model.enums.OutboxStatus;

/** Durable event plus delivery state; not an authorization result or a WebSocket session. */
public class PermissionOutboxEvent {
    private UUID eventId;
    private PermissionEventType eventType;
    private Long workspaceId;
    private String sessionId;
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    private Long documentId;
    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }
    private Long userId;
    private Long workspacePermissionVersion;
    private Instant createdAt;
    private OutboxStatus status;
    private Instant publishedAt;
    private Integer attempts;
    private Instant nextAttemptAt;
    private UUID claimToken;
    private Instant lockedUntil;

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

    public OutboxStatus getStatus() { return status; }
    public void setStatus(OutboxStatus status) { this.status = status; }

    public Instant getPublishedAt() { return publishedAt; }
    public void setPublishedAt(Instant publishedAt) { this.publishedAt = publishedAt; }

    public Integer getAttempts() { return attempts; }
    public void setAttempts(Integer attempts) { this.attempts = attempts; }

    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public void setNextAttemptAt(Instant nextAttemptAt) { this.nextAttemptAt = nextAttemptAt; }

    public UUID getClaimToken() { return claimToken; }
    public void setClaimToken(UUID claimToken) { this.claimToken = claimToken; }

    public Instant getLockedUntil() { return lockedUntil; }
    public void setLockedUntil(Instant lockedUntil) { this.lockedUntil = lockedUntil; }
}
