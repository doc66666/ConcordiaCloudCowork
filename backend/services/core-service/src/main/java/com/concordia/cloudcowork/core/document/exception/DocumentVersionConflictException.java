package com.concordia.cloudcowork.core.document.exception;

public class DocumentVersionConflictException extends RuntimeException {
    public DocumentVersionConflictException() {
        super("Document node has changed; reload it before retrying");
    }
}
