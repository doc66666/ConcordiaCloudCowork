package com.concordia.cloudcowork.core.chat;

import java.util.UUID;

/** 仅供投递领取使用，与 core.chat_delivery 的字段对应。 */
public class ChatDelivery {
    private UUID eventId;
    private UUID claimToken;
    private String payload;
    private int attempts;
    public UUID getEventId() { return eventId; }
    public void setEventId(UUID value) { eventId = value; }
    public UUID getClaimToken() { return claimToken; }
    public void setClaimToken(UUID value) { claimToken = value; }
    public String getPayload() { return payload; }
    public void setPayload(String value) { payload = value; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int value) { attempts = value; }
}
