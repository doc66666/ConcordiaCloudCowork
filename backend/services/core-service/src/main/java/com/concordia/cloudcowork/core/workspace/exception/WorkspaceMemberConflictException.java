package com.concordia.cloudcowork.core.workspace.exception;

public class WorkspaceMemberConflictException extends RuntimeException {
    public WorkspaceMemberConflictException() {
        super("Workspace membership changed; retry with the latest member state");
    }
}
