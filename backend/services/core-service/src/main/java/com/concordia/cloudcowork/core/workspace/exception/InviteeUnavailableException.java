package com.concordia.cloudcowork.core.workspace.exception;

public class InviteeUnavailableException extends RuntimeException {
    public InviteeUnavailableException() {
        super("Invitee account does not exist or is unavailable");
    }
}
