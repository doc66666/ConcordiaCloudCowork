package com.concordia.cloudcowork.collaborationservice.model.dto;

import com.concordia.cloudcowork.collaborationservice.model.enums.DocumentUpdateAppendStatus;

/** Java 日志 Service 的返回值；不直接作为浏览器 ACK。 */
public class DocumentUpdateAppendResultDto {
    private DocumentUpdateAppendStatus status;
    private long serverSeq;

    public DocumentUpdateAppendStatus getStatus() { return status; }
    public void setStatus(DocumentUpdateAppendStatus status) { this.status = status; }
    public long getServerSeq() { return serverSeq; }
    public void setServerSeq(long serverSeq) { this.serverSeq = serverSeq; }
}
