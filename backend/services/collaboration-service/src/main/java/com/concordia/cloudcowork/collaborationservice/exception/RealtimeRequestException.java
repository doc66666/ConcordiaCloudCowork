package com.concordia.cloudcowork.collaborationservice.exception;

import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;

/** Service 抛业务错误，后续由 Netty Handler 包装为 ERROR 控制消息。 */
public class RealtimeRequestException extends RuntimeException {
    private final RealtimeErrorCode code;

    public RealtimeRequestException(RealtimeErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public RealtimeErrorCode getCode() { return code; }
}
