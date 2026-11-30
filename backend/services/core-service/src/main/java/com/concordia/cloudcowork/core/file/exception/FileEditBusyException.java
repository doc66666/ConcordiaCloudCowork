package com.concordia.cloudcowork.core.file.exception;

public class FileEditBusyException extends RuntimeException {
    public FileEditBusyException() { super("The file is being edited; try again after the active editor releases it"); }
}
