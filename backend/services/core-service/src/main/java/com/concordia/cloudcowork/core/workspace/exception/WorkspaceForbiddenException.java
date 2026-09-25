package com.concordia.cloudcowork.core.workspace.exception;

public class WorkspaceForbiddenException extends RuntimeException {
    public WorkspaceForbiddenException() {
        super("You do not have permission to perform this workspace action");
    }
}
