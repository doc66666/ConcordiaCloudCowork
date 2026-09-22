package com.concordia.cloudcowork.core.identity.exception;

public class LoginRateLimitExceededException extends RuntimeException {

    public LoginRateLimitExceededException() {
        super("Too many login attempts, please try again later");
    }
}
