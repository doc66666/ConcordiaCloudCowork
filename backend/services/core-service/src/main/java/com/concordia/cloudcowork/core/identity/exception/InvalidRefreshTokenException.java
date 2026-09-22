package com.concordia.cloudcowork.core.identity.exception;

public class InvalidRefreshTokenException extends RuntimeException {

    public InvalidRefreshTokenException() {
        super("Refresh token is missing, expired, revoked, or invalid");
    }
}
