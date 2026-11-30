package com.concordia.cloudcowork.core.workspace.exception;

public class InvalidWorkspaceListRequestException extends RuntimeException {
    public InvalidWorkspaceListRequestException() {
        super("Limit must be between 1 and 100 and offset must not be negative");
    }
}
