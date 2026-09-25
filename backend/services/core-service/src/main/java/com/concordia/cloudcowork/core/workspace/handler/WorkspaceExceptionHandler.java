package com.concordia.cloudcowork.core.workspace.handler;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.exception.InvalidWorkspaceListRequestException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceVersionConflictException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WorkspaceExceptionHandler {

    @ExceptionHandler(WorkspaceNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleNotFound(WorkspaceNotFoundException exception) {
        return ApiResponse.fail("WORKSPACE_NOT_FOUND", exception.getMessage());
    }

    @ExceptionHandler(WorkspaceForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public ApiResponse<Void> handleForbidden(WorkspaceForbiddenException exception) {
        return ApiResponse.fail("WORKSPACE_FORBIDDEN", exception.getMessage());
    }

    @ExceptionHandler(WorkspaceVersionConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleVersionConflict(WorkspaceVersionConflictException exception) {
        return ApiResponse.fail("WORKSPACE_VERSION_CONFLICT", exception.getMessage());
    }

    @ExceptionHandler(InvalidWorkspaceListRequestException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> handleInvalidListRequest(InvalidWorkspaceListRequestException exception) {
        return ApiResponse.fail("INVALID_WORKSPACE_LIST_REQUEST", exception.getMessage());
    }
}
