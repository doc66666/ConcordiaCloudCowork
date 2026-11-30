package com.concordia.cloudcowork.core.file.storage;

public class FileStorageException extends RuntimeException {
    public FileStorageException(String message) { super(message); }
    public FileStorageException(Throwable cause) { super("File storage is temporarily unavailable",cause); }
}
