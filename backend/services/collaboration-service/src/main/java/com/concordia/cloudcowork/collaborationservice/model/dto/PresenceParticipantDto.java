package com.concordia.cloudcowork.collaborationservice.model.dto;

/** 临时在线状态，不是用户实体，也不落 SQL。身份由服务端票据填充。 */
public class PresenceParticipantDto {
    private String connectionId;
    private String userId;
    private String clientInstanceId;
    private String generation;
    private String anchor;
    private String head;

    public String getConnectionId() { return connectionId; }
    public void setConnectionId(String connectionId) { this.connectionId = connectionId; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
    public String getGeneration() { return generation; }
    public void setGeneration(String generation) { this.generation = generation; }
    public String getAnchor() { return anchor; }
    public void setAnchor(String anchor) { this.anchor = anchor; }
    public String getHead() { return head; }
    public void setHead(String head) { this.head = head; }
}
