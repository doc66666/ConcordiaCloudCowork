package com.concordia.cloudcowork.core.identity.exception;

public class RefreshTokenReuseException extends RuntimeException {

    public RefreshTokenReuseException() {
        super("Refresh token reuse was detected; the session has been revoked");
    }
}
