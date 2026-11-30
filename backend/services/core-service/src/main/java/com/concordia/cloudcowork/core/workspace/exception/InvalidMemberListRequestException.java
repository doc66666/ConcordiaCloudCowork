package com.concordia.cloudcowork.core.workspace.exception;

public class InvalidMemberListRequestException extends RuntimeException {
    public InvalidMemberListRequestException() {
        super("Member list limit must be 1-100 and offset must not be negative");
    }
}
