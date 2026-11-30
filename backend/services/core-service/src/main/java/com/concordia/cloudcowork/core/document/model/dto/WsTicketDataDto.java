package com.concordia.cloudcowork.core.document.model.dto;

import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import java.time.Instant;

/**
 * Redis 的跨服务票据数据 v1，不返回前端，不包含原始 ticket。
 * permissionVersion 是空间的权限版本；不是文件 rowVersion，也不是成员自身的版本。
 * role/version 只代表签发时的快照，后续 JOIN 必须复核当前权限。
 */
public class WsTicketDataDto {
    private String sessionId;
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    private int schemaVersion = 1;
    private Long userId;
    private Long workspaceId;
    private Long documentId;
    private DocumentNodeType nodeType;
    private String role;
    private Long permissionVersion;
    private String deviceId;
    private String clientInstanceId;
    private Instant issuedAt;
    private Instant expiresAt;

    public int getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(int schemaVersion) { this.schemaVersion = schemaVersion; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(Long workspaceId) { this.workspaceId = workspaceId; }
    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }
    public DocumentNodeType getNodeType() { return nodeType; }
    public void setNodeType(DocumentNodeType nodeType) { this.nodeType = nodeType; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public Long getPermissionVersion() { return permissionVersion; }
    public void setPermissionVersion(Long permissionVersion) { this.permissionVersion = permissionVersion; }
    public String getDeviceId() { return deviceId; }
    public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
    public Instant getIssuedAt() { return issuedAt; }
    public void setIssuedAt(Instant issuedAt) { this.issuedAt = issuedAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
}
