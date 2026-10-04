package com.concordia.cloudcowork.collaborationservice.exception;
public class InvalidWsTicketException extends RuntimeException {
    public InvalidWsTicketException() { super("Invalid or expired ticket"); }
}
