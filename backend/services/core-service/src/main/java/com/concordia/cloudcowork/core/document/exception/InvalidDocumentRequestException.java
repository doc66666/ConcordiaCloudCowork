package com.concordia.cloudcowork.core.document.exception;

public class InvalidDocumentRequestException extends RuntimeException {
    public InvalidDocumentRequestException() {
        super("Node name, type or parent ID is invalid");
    }

    public InvalidDocumentRequestException(String message) {
        super(message);
    }
}
