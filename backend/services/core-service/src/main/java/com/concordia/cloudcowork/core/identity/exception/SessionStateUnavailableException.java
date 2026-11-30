package com.concordia.cloudcowork.core.identity.exception;
public class SessionStateUnavailableException extends RuntimeException {
    public SessionStateUnavailableException(Throwable cause) { super("Login session state temporarily unavailable", cause); }
}
