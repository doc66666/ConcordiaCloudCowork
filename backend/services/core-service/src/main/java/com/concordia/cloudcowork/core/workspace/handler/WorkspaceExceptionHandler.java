package com.concordia.cloudcowork.core.workspace.handler;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.exception.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WorkspaceExceptionHandler {
    @ExceptionHandler(InvalidMemberListRequestException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> handleInvalidMemberList(InvalidMemberListRequestException exception) {
        return ApiResponse.fail("INVALID_MEMBER_LIST_REQUEST", exception.getMessage());
    }

    @ExceptionHandler(InvalidMemberRoleException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> handleInvalidMemberRole(InvalidMemberRoleException exception) {
        return ApiResponse.fail("INVALID_MEMBER_ROLE", exception.getMessage());
    }

    @ExceptionHandler(WorkspaceMemberNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleMemberNotFound(WorkspaceMemberNotFoundException exception) {
        return ApiResponse.fail("WORKSPACE_MEMBER_NOT_FOUND", exception.getMessage());
    }

    @ExceptionHandler(WorkspaceMemberConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleMemberConflict(WorkspaceMemberConflictException exception) {
        return ApiResponse.fail("WORKSPACE_MEMBER_CONFLICT", exception.getMessage());
    }

    @ExceptionHandler(InvitationUnavailableException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleInvitationUnavailable(InvitationUnavailableException exception) {
        return ApiResponse.fail("INVITATION_UNAVAILABLE", exception.getMessage());
    }

    @ExceptionHandler(InviteeUnavailableException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleInviteeUnavailable(InviteeUnavailableException exception) {
        return ApiResponse.fail("INVITEE_UNAVAILABLE", exception.getMessage());
    }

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

    @ExceptionHandler(InvitationNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> handleInvitationNotFound(InvitationNotFoundException exception) {
        return ApiResponse.fail("INVITATION_NOT_FOUND", exception.getMessage());
    }

    @ExceptionHandler(InvitationConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleInvitationConflict(InvitationConflictException exception) {
        return ApiResponse.fail("INVITATION_CONFLICT", exception.getMessage());
    }

}
