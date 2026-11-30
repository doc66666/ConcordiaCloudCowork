package com.concordia.cloudcowork.core.document.exception;

/** 不携带 Redis 异常原文，避免 key/凭证进入公共响应或上层日志。 */
public class WsTicketUnavailableException extends RuntimeException {
    public WsTicketUnavailableException() {
        super("WebSocket ticket service is temporarily unavailable");
    }
}
