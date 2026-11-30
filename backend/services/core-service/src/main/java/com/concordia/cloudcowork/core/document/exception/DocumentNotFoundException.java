package com.concordia.cloudcowork.core.document.exception;

public class DocumentNotFoundException extends RuntimeException {
    public DocumentNotFoundException() {
        super("Document node does not exist in this workspace");
    }
}
