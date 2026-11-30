package com.concordia.cloudcowork.collaborationservice.model.entity;

/** serverSeq 只描述 payload 覆盖的水位；durableSeq 可以更高，其差额保存在增量表。 */
public class DocumentSnapshot {
    private long durableSeq;
    public long getDurableSeq() { return durableSeq; }
    public void setDurableSeq(long durableSeq) { this.durableSeq = durableSeq; }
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
    public DocumentSnapshot(long serverSeq, byte[] payload) {
        this.serverSeq = serverSeq; this.durableSeq = serverSeq; this.payload = payload;
    }
    public long getServerSeq() { return serverSeq; }
    public void setServerSeq(long serverSeq) { this.serverSeq = serverSeq; }
    public byte[] getPayload() { return payload; }
    public void setPayload(byte[] payload) { this.payload = payload; }
}
