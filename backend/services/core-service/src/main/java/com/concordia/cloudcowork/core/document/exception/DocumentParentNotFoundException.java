package com.concordia.cloudcowork.core.document.exception;

public class DocumentParentNotFoundException extends RuntimeException {
    public DocumentParentNotFoundException() {
        super("Parent node does not exist in this workspace");
    }
}
