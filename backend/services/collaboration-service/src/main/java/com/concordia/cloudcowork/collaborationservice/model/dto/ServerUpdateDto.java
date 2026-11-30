package com.concordia.cloudcowork.collaborationservice.model.dto;

/** 从日志读取后用于分发的同一份更新；跨线程交接后不得修改字段或 payload。 */
public class ServerUpdateDto {
    // 服务端恢复代次，不接受客户端指定；避免恢复后复用序号被旧连接误认。
    private String generation;
    public String getGeneration() { return generation; }
    public void setGeneration(String generation) { this.generation = generation; }
    private long documentId;
    private long serverSeq;
    private String clientInstanceId;
    private long clientSeq;
    private byte[] payload;

    public long getDocumentId() { return documentId; }
    public void setDocumentId(long documentId) { this.documentId = documentId; }
    public long getServerSeq() { return serverSeq; }
    public void setServerSeq(long serverSeq) { this.serverSeq = serverSeq; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
    public long getClientSeq() { return clientSeq; }
    public void setClientSeq(long clientSeq) { this.clientSeq = clientSeq; }
    public byte[] getPayload() { return payload; }
    public void setPayload(byte[] payload) { this.payload = payload; }
}
