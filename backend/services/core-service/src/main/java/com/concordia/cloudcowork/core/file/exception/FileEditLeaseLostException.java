package com.concordia.cloudcowork.core.file.exception;

public class FileEditLeaseLostException extends RuntimeException {
    public FileEditLeaseLostException() { super("The edit permit expired or does not belong to this session; keep the local draft and reacquire permission"); }
}
