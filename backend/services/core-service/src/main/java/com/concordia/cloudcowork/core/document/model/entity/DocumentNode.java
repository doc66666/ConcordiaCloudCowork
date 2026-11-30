package com.concordia.cloudcowork.core.document.model.entity;

import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;

import java.time.Instant;

/**
 * 文件夹、协作文档或普通文件的目录条目，与 core.document_node 的字段一一对应。
 * 不包含正文、上传文件字节或权限缓存；使用普通 JavaBean 供 MyBatis 和业务层传递。
 */
public class DocumentNode {
    private Long id;
    private Long workspaceId;
    /** 直接父文件夹 ID；null 表示空间根目录，不能用 0 替代。 */
    private Long parentId;
    /** 展示名称，与结构路径分离；同一目录内区分大小写且不允许重名。 */
    private String name;
    private DocumentNodeType type;
    /**
     * 从空间根开始、包含自身的完整 ID 路径，例如 w7.n10.n20。
     * 数据库存为 ltree；Java 使用 String，不额外包装路径对象。
     * Mapper 查询使用 path::text AS path，写入使用 CAST(#{path} AS public.ltree)。
     */
    private String path;
    private Long createdBy;
    private Instant createdAt;
    private Instant updatedAt;
    /** 节点元数据的乐观锁版本，初始为 0；不是空间 permission_version。 */
    private Long rowVersion;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(Long workspaceId) { this.workspaceId = workspaceId; }
    public Long getParentId() { return parentId; }
    public void setParentId(Long parentId) { this.parentId = parentId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public DocumentNodeType getType() { return type; }
    public void setType(DocumentNodeType type) { this.type = type; }
    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }
    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Long getRowVersion() { return rowVersion; }
    public void setRowVersion(Long rowVersion) { this.rowVersion = rowVersion; }
}
