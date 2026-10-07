package com.concordia.cloudcowork.collaborationservice.model.dto;

/** 绑定 core 内部接口响应；两个服务只共享 JSON 契约，不共享实体/Mapper JAR。 */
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
