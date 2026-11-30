package com.concordia.cloudcowork.core.workspace.exception;

public class WorkspaceVersionConflictException extends RuntimeException {
    public WorkspaceVersionConflictException() {
        super("Workspace changed since you last loaded it; reload and retry");
    }
}
