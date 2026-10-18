package com.concordia.cloudcowork.collaborationservice.model.entity;

/** PostgreSQL 中已提交的完整 Yjs 状态，以及它覆盖的连续日志水位。 */
public class DocumentSnapshot {
    private String recoveryId = "0";
    public String getRecoveryId() { return recoveryId; }
    public void setRecoveryId(String recoveryId) { this.recoveryId = recoveryId; }
    private boolean deleted;
    public boolean isDeleted() { return deleted; }
    public void setDeleted(boolean deleted) { this.deleted = deleted; }
    private String generation;
    public String getGeneration() { return generation; }
    public void setGeneration(String generation) { this.generation = generation; }
    private long serverSeq;
    private byte[] payload;
    public DocumentSnapshot(long serverSeq, byte[] payload) { this.serverSeq = serverSeq; this.payload = payload; }
    public long getServerSeq() { return serverSeq; }
    public void setServerSeq(long serverSeq) { this.serverSeq = serverSeq; }
    public byte[] getPayload() { return payload; }
    public void setPayload(byte[] payload) { this.payload = payload; }
}
