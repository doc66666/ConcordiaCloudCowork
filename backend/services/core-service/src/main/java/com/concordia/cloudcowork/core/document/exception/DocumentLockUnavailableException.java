package com.concordia.cloudcowork.core.document.exception;

public class DocumentLockUnavailableException extends RuntimeException {
    public DocumentLockUnavailableException(Throwable cause) {
        super("文件操作暂时不可用，请稍后重试", cause);
    }
}
