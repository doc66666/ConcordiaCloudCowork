package com.concordia.cloudcowork.core.file.model.entity;

import java.time.Instant;

/** core.file_object 表字段；name 和 rowVersion 是与目录条目联查得到的名称及版本。 */
public class FileObject {
    private Long nodeId;
    private String objectKey;
    private long sizeBytes;
    private Instant createdAt;
    private String name;
    private Long rowVersion;
    public Long getRowVersion() { return rowVersion; }
    public void setRowVersion(Long value) { rowVersion = value; }
    public Long getNodeId() { return nodeId; }
    public void setNodeId(Long value) { nodeId = value; }
    public String getObjectKey() { return objectKey; }
    public void setObjectKey(String value) { objectKey = value; }
    public long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(long value) { sizeBytes = value; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant value) { createdAt = value; }
    public String getName() { return name; }
    public void setName(String value) { name = value; }
}
