package com.concordia.cloudcowork.core.file.exception;

public class FileReadTooLargeException extends RuntimeException {
    public FileReadTooLargeException() { super("File exceeds the requested read size limit"); }
}
