package com.concordia.cloudcowork.core.document.model.dto;

/** 内部验权接口的最小结果；不是票据，不携带客户端身份或密钥。 */
public class DocumentAccessDto {
    private Long documentId;
    private Long workspaceId;
    private String role;
    private Long permissionVersion;

    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }
    public Long getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(Long workspaceId) { this.workspaceId = workspaceId; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public Long getPermissionVersion() { return permissionVersion; }
    public void setPermissionVersion(Long permissionVersion) { this.permissionVersion = permissionVersion; }
}
