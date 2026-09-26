package com.concordia.cloudcowork.core.workspace.exception;

public class WorkspaceMemberNotFoundException extends RuntimeException {
    public WorkspaceMemberNotFoundException() {
        super("Workspace member not found");
    }
}
