package com.concordia.cloudcowork.core.identity.exception;

public class EmailAlreadyExistsException extends RuntimeException {

    public EmailAlreadyExistsException(Throwable cause) {
        super("Email is already registered", cause);
    }
}
