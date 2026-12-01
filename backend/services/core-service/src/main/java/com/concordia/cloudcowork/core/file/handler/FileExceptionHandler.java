package com.concordia.cloudcowork.core.file.handler;

import com.concordia.cloudcowork.core.file.storage.FileStorageException;
import com.concordia.cloudcowork.core.file.exception.FileEditBusyException;
import com.concordia.cloudcowork.core.file.exception.FileEditLeaseLostException;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class FileExceptionHandler {
    @ExceptionHandler(com.concordia.cloudcowork.core.file.exception.FileReadTooLargeException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public ApiResponse<Void> readTooLarge() { return ApiResponse.fail("FILE_TOO_LARGE","File exceeds the requested read size limit"); }

    @ExceptionHandler(FileEditBusyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> busy(FileEditBusyException e) { return ApiResponse.fail("FILE_EDIT_BUSY",e.getMessage()); }

    @ExceptionHandler(FileEditLeaseLostException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> leaseLost(FileEditLeaseLostException e) { return ApiResponse.fail("FILE_EDIT_LEASE_LOST",e.getMessage()); }

    @ExceptionHandler(FileStorageException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ApiResponse<Void> storage() { return ApiResponse.fail("FILE_STORAGE_UNAVAILABLE","File storage temporarily unavailable"); }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public ApiResponse<Void> tooLarge() { return ApiResponse.fail("FILE_TOO_LARGE","Maximum file size is 10 MiB"); }

    @ExceptionHandler({MultipartException.class,MissingServletRequestPartException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> multipart() { return ApiResponse.fail("INVALID_FILE_UPLOAD","Expected multipart field 'file'"); }
}
