package com.concordia.cloudcowork.core.document.exception;

public class DocumentMoveInvalidTargetException extends RuntimeException {
    public DocumentMoveInvalidTargetException() {
        super("A node cannot be moved into itself or its descendants");
    }
}
