package com.concordia.cloudcowork.core.file.model.entity;

import com.concordia.cloudcowork.core.file.model.enums.FileEditMode;
import java.time.Instant;

/** A short-lived permit. The token is returned only to its authenticated owner. */
public class FileEditLease {
    private String token;
    private long nodeId;
    private long userId;
    private String clientId;
    private FileEditMode mode;
    private Instant expiresAt;

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token; }
    public long getNodeId() { return nodeId; }
    public void setNodeId(long nodeId) { this.nodeId = nodeId; }
    public long getUserId() { return userId; }
    public void setUserId(long userId) { this.userId = userId; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public FileEditMode getMode() { return mode; }
    public void setMode(FileEditMode mode) { this.mode = mode; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
}
