package com.concordia.cloudcowork.core.workspace.exception;

public class InvalidMemberRoleException extends RuntimeException {
    public InvalidMemberRoleException() {
        super("Role must be ADMIN, EDITOR, or VIEWER");
    }
}
