package com.concordia.cloudcowork.core.document.handler;

import com.concordia.cloudcowork.core.document.exception.DocumentAlreadyExistedException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFolderException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import com.concordia.cloudcowork.core.document.exception.DocumentTreeBusyException;
import com.concordia.cloudcowork.core.document.exception.DocumentLockUnavailableException;
import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentVersionConflictException;
import com.concordia.cloudcowork.core.document.exception.DocumentMoveInvalidTargetException;
import com.concordia.cloudcowork.core.document.exception.DocumentDeleteLimitExceededException;
import com.concordia.cloudcowork.core.document.exception.WsTicketUnavailableException;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DocumentExceptionHandler {
    @ExceptionHandler(WsTicketUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ApiResponse<Void> handleTicketUnavailable(WsTicketUnavailableException e) {
        return ApiResponse.fail("WS_TICKET_UNAVAILABLE", e.getMessage());
    }

    @ExceptionHandler(DocumentDeleteLimitExceededException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleDeleteLimit(DocumentDeleteLimitExceededException e) {
        return ApiResponse.fail("DOCUMENT_DELETE_LIMIT_EXCEEDED", e.getMessage());
    }

    @ExceptionHandler(DocumentMoveInvalidTargetException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleInvalidMoveTarget(DocumentMoveInvalidTargetException e) {
        return ApiResponse.fail("DOCUMENT_MOVE_INVALID_TARGET", e.getMessage());
    }

    @ExceptionHandler(DocumentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleNodeNotFound(DocumentNotFoundException e) {
        return ApiResponse.fail("DOCUMENT_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(DocumentVersionConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleVersionConflict(DocumentVersionConflictException e) {
        return ApiResponse.fail("DOCUMENT_VERSION_CONFLICT", e.getMessage());
    }

    @ExceptionHandler(DocumentTreeBusyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleTreeBusy(DocumentTreeBusyException e) {
        return ApiResponse.fail("DOCUMENT_TREE_BUSY", e.getMessage());
    }

    @ExceptionHandler(DocumentLockUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ApiResponse<Void> handleLockUnavailable(DocumentLockUnavailableException e) {
        return ApiResponse.fail("DOCUMENT_LOCK_UNAVAILABLE", e.getMessage());
    }

    @ExceptionHandler(DocumentAlreadyExistedException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleAlreadyExists(DocumentAlreadyExistedException e){
        return ApiResponse.fail("DOCUMENT_ALREADY_EXISTED", e.getMessage());
    }

    @ExceptionHandler(DocumentParentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleParentNotFound(DocumentParentNotFoundException e) {
        return ApiResponse.fail("DOCUMENT_PARENT_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(DocumentParentNotFolderException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleParentNotFolder(DocumentParentNotFolderException e) {
        return ApiResponse.fail("DOCUMENT_PARENT_NOT_FOLDER", e.getMessage());
    }

    @ExceptionHandler(InvalidDocumentRequestException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> handleInvalidRequest(InvalidDocumentRequestException e) {
        return ApiResponse.fail("INVALID_DOCUMENT_REQUEST", e.getMessage());
    }

}
