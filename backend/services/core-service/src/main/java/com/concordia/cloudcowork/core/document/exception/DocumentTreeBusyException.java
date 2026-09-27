package com.concordia.cloudcowork.core.document.exception;

public class DocumentTreeBusyException extends RuntimeException {
    public DocumentTreeBusyException() {
        super("空间文件结构正在修改，请稍后重试");
    }
}
