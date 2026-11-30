package com.concordia.cloudcowork.core.identity.exception;
public class SessionChangedException extends RuntimeException {
    public SessionChangedException() { super("Login session changed; the previous operation was not replayed"); }
}
