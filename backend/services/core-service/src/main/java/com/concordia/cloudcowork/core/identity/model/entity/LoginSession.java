package com.concordia.cloudcowork.core.identity.model.entity;

import java.time.Instant;

/** Stable login family, independent of each rotating refresh token. */
public class LoginSession {
    private String id;
    private Long userId;
    private Instant expiresAt;
    private Instant revokedAt;
    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Instant getRevokedAt() { return revokedAt; }
    public void setRevokedAt(Instant revokedAt) { this.revokedAt = revokedAt; }
}
