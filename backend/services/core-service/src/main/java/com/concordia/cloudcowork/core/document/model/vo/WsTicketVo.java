package com.concordia.cloudcowork.core.document.model.vo;

import java.time.Instant;

/** URL 包含短期凭证，不记录日志，不放入浏览器持久存储。 */
public class WsTicketVo {
    private String webSocketUrl;
    private long expiresInSeconds;
    private Instant expiresAt;

    public WsTicketVo(String webSocketUrl, long expiresInSeconds, Instant expiresAt) {
        this.webSocketUrl = webSocketUrl;
        this.expiresInSeconds = expiresInSeconds;
        this.expiresAt = expiresAt;
    }

    public String getWebSocketUrl() { return webSocketUrl; }
    public void setWebSocketUrl(String webSocketUrl) { this.webSocketUrl = webSocketUrl; }
    public long getExpiresInSeconds() { return expiresInSeconds; }
    public void setExpiresInSeconds(long expiresInSeconds) { this.expiresInSeconds = expiresInSeconds; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
}
