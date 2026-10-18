package com.concordia.cloudcowork.collaborationservice.model.entity;
import com.concordia.cloudcowork.collaborationservice.model.enums.DocumentRecoveryStatus;

/** 持久化恢复任务，也是将来 ChatService 通知的来源；不保存客户端凭据。 */
public class DocumentRecovery {
    private String recoveryId;
    private DocumentRecoveryStatus status;
    private int attempts;
    public String getRecoveryId() { return recoveryId; }
    public void setRecoveryId(String value) { recoveryId = value; }
    public DocumentRecoveryStatus getStatus() { return status; }
    public void setStatus(DocumentRecoveryStatus value) { status = value; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int value) { attempts = value; }
}
