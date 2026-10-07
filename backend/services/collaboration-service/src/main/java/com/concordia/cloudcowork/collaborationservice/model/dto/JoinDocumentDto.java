package com.concordia.cloudcowork.collaborationservice.model.dto;

/**
 * 对应 JOIN 控制消息的 data 字段，不包含 v/type/requestId 外层信封。
 * ID/序号以十进制字符串传输，避免 JavaScript 大整数精度问题。
 */
public class JoinDocumentDto {
    private String documentId;
    private String clientInstanceId;
    private String lastSeenServerSeq;
    private Integer schemaVersion;

    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
    public String getLastSeenServerSeq() { return lastSeenServerSeq; }
    public void setLastSeenServerSeq(String lastSeenServerSeq) { this.lastSeenServerSeq = lastSeenServerSeq; }
    public Integer getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(Integer schemaVersion) { this.schemaVersion = schemaVersion; }
}
