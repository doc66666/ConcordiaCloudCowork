package com.concordia.cloudcowork.core.document.exception;

public class DocumentDeleteLimitExceededException extends RuntimeException {
    public DocumentDeleteLimitExceededException(int limit) {
        super("Subtree exceeds the synchronous deletion limit of " + limit + " nodes; nothing was deleted");
    }
}
