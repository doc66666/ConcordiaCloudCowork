package com.concordia.cloudcowork.core.document.exception;

public class DocumentParentNotFolderException extends RuntimeException {
    public DocumentParentNotFolderException() {
        super("Parent node must be a folder");
    }
}
