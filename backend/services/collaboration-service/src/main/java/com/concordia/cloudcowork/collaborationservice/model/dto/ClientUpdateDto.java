package com.concordia.cloudcowork.collaborationservice.model.dto;

/** 一次客户端编辑消息；payload 为独立 byte[]，不持有 Netty 引用计数缓冲区。 */
public class ClientUpdateDto {
    // 服务端恢复代次，不接受客户端指定；避免恢复后复用序号被旧连接误认。
    private String generation;
    public String getGeneration() { return generation; }
    public void setGeneration(String generation) { this.generation = generation; }
    private String agentEditIdentity = "";
    private String expectedHead = "";
    public String getAgentEditIdentity() { return agentEditIdentity; }
    public void setAgentEditIdentity(String value) { agentEditIdentity=value; }
    public String getExpectedHead() { return expectedHead; }
    public void setExpectedHead(String value) { expectedHead=value; }
    private long documentId;
    private long ownerEpoch;
    private String clientInstanceId;
    private long clientSeq;
    private byte[] payload;

    public long getDocumentId() { return documentId; }
    public void setDocumentId(long documentId) { this.documentId = documentId; }
    public long getOwnerEpoch() { return ownerEpoch; }
    public void setOwnerEpoch(long ownerEpoch) { this.ownerEpoch = ownerEpoch; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
    public long getClientSeq() { return clientSeq; }
    public void setClientSeq(long clientSeq) { this.clientSeq = clientSeq; }
    public byte[] getPayload() { return payload; }
    public void setPayload(byte[] payload) { this.payload = payload; }
}
