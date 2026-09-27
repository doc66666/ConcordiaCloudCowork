package com.concordia.cloudcowork.core.document.exception;

public class DocumentAlreadyExistedException extends RuntimeException {
    public DocumentAlreadyExistedException() {
        super("A node with this name already exists in the parent folder");
    }
}
