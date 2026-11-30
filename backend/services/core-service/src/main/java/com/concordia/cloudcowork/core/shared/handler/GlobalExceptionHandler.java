package com.concordia.cloudcowork.core.shared.handler;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(com.concordia.cloudcowork.core.identity.exception.SessionChangedException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> sessionChanged() { return ApiResponse.fail("SESSION_CHANGED", "Login session changed; please reload"); }

    @ExceptionHandler(com.concordia.cloudcowork.core.identity.exception.SessionStateUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ApiResponse<Void> sessionUnavailable() { return ApiResponse.fail("AUTH_STATE_UNAVAILABLE", "Authentication state temporarily unavailable; please retry"); }

    @ExceptionHandler({org.springframework.web.servlet.resource.NoResourceFoundException.class,
            org.springframework.web.servlet.NoHandlerFoundException.class})
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<Void> notFound() { return ApiResponse.fail("NOT_FOUND", "Requested resource does not exist"); }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public org.springframework.http.ResponseEntity<ApiResponse<Void>> methodNotAllowed(org.springframework.web.HttpRequestMethodNotSupportedException e) {
        return org.springframework.http.ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).headers(e.getHeaders())
                .body(ApiResponse.fail("METHOD_NOT_ALLOWED", "HTTP method is not supported for this resource"));
    }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public org.springframework.http.ResponseEntity<ApiResponse<Void>> unsupportedMedia(org.springframework.web.HttpMediaTypeNotSupportedException e) {
        return org.springframework.http.ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).headers(e.getHeaders())
                .body(ApiResponse.fail("UNSUPPORTED_MEDIA_TYPE", "Request Content-Type is not supported"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> handleValidationFailure() {
        return ApiResponse.fail("VALIDATION_ERROR", "Request parameters are invalid");
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> handleMalformedRequest() {
        return ApiResponse.fail("INVALID_REQUEST", "Request body or parameter has an invalid format");
    }

    @ExceptionHandler(DataAccessException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ApiResponse<Void> handleDatabaseFailure(DataAccessException exception) {
        log.error("Database operation failed", exception);
        return ApiResponse.fail("DATABASE_ERROR", "Database operation failed");
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ApiResponse<Void> handleUnexpectedFailure(Exception exception) {
        log.error("Unexpected backend error", exception);
        return ApiResponse.fail("INTERNAL_SERVER_ERROR", "An unexpected server error occurred");
    }
}
