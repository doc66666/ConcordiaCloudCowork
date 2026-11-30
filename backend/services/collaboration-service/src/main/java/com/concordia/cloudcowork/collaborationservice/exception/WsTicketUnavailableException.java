package com.concordia.cloudcowork.collaborationservice.exception;
public class WsTicketUnavailableException extends RuntimeException {
    public WsTicketUnavailableException() { super("Ticket service unavailable"); }
}
