package com.concordia.cloudcowork.core.identity.handler;

import com.concordia.cloudcowork.core.identity.exception.EmailAlreadyExistsException;
import com.concordia.cloudcowork.core.identity.exception.InvalidCredentialsException;
import com.concordia.cloudcowork.core.identity.exception.LoginRateLimitExceededException;
import com.concordia.cloudcowork.core.identity.exception.InvalidRefreshTokenException;
import com.concordia.cloudcowork.core.identity.exception.RefreshTokenReuseException;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 只处理 identity 业务产生的异常。
 */
@RestControllerAdvice
public class IdentityExceptionHandler {

    @ExceptionHandler(EmailAlreadyExistsException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleEmailAlreadyExists(
            EmailAlreadyExistsException exception) {
        return ApiResponse.fail("EMAIL_ALREADY_EXISTS", exception.getMessage());
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ApiResponse<Void> handleInvalidCredentials(
            InvalidCredentialsException exception) {
        return ApiResponse.fail("INVALID_CREDENTIALS", exception.getMessage());
    }

    @ExceptionHandler(LoginRateLimitExceededException.class)
    @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    public ApiResponse<Void> handleLoginRateLimitExceeded(
            LoginRateLimitExceededException exception) {
        return ApiResponse.fail("TOO_MANY_ATTEMPTS", exception.getMessage());
    }

    @ExceptionHandler(InvalidRefreshTokenException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ApiResponse<Void> handleInvalidRefreshToken(
            InvalidRefreshTokenException exception) {
        return ApiResponse.fail("INVALID_REFRESH_TOKEN", exception.getMessage());
    }

    @ExceptionHandler(RefreshTokenReuseException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<Void> handleRefreshTokenReuse(
            RefreshTokenReuseException exception) {
        return ApiResponse.fail("REFRESH_TOKEN_REUSED", exception.getMessage());
    }
}
