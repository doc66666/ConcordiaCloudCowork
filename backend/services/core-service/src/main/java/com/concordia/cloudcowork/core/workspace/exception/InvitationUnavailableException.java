package com.concordia.cloudcowork.core.workspace.exception;

public class InvitationUnavailableException extends RuntimeException {
    public InvitationUnavailableException() {
        super("This invitation cannot be accepted");
    }
}
