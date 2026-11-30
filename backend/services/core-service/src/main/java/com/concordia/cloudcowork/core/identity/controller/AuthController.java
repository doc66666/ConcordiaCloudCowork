package com.concordia.cloudcowork.core.identity.controller;

import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.dto.LoginRequestDto;
import com.concordia.cloudcowork.core.identity.service.AccessTokenBlacklistService;
import com.concordia.cloudcowork.core.identity.service.CredentialService;
import com.concordia.cloudcowork.core.identity.exception.InvalidRefreshTokenException;
import com.concordia.cloudcowork.core.identity.exception.RefreshTokenReuseException;
import com.concordia.cloudcowork.core.identity.service.RefreshSessionService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private static final String REFRESH_TOKEN_COOKIE = "concordia_cloud_cowork_refresh";

    private final CredentialService credentialService;
    private final RefreshSessionService refreshSessionService;
    private final AccessTokenBlacklistService accessTokenBlacklistService;
    private final long refreshTokenTtlSeconds;
    private final boolean refreshCookieSecure;

    public AuthController(
            CredentialService credentialService,
            RefreshSessionService refreshSessionService,
            AccessTokenBlacklistService accessTokenBlacklistService,
            @Value("${app.auth.refresh-token-ttl-seconds}")
            long refreshTokenTtlSeconds,
            @Value("${app.auth.refresh-cookie-secure}")
            boolean refreshCookieSecure) {
        this.credentialService = credentialService;
        this.refreshSessionService = refreshSessionService;
        this.accessTokenBlacklistService = accessTokenBlacklistService;
        this.refreshTokenTtlSeconds = refreshTokenTtlSeconds;
        this.refreshCookieSecure = refreshCookieSecure;
    }

    @PostMapping("/login")
    public ApiResponse<LoginDto> login(
            @Valid @RequestBody LoginRequestDto loginRequestDto,
            HttpServletResponse response) {
        LoginDto loginDto = credentialService.login(loginRequestDto);
        setRefreshTokenCookie(response, loginDto.getRefreshToken());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");

        return ApiResponse.ok(loginDto);
    }

    @PostMapping("/refresh")
    public ApiResponse<LoginDto> refresh(
            @CookieValue(name = REFRESH_TOKEN_COOKIE, required = false)
            String refreshToken,
            @RequestHeader(value = "X-Session-ID", required = false) String expectedSid,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        try {
            LoginDto loginDto = refreshSessionService.rotate(refreshToken, expectedSid);
            setRefreshTokenCookie(response, loginDto.getRefreshToken());
            return ApiResponse.ok(loginDto);
        } catch (InvalidRefreshTokenException | RefreshTokenReuseException exception) {
            clearRefreshTokenCookie(response);
            throw exception;
        }
    }

    @PostMapping("/logout")
    public ApiResponse<Boolean> logout(
            @CookieValue(name = REFRESH_TOKEN_COOKIE, required = false)
            String refreshToken,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "X-Session-ID", required = false) String expectedSid,
            HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        boolean loggedOut = refreshSessionService.logout(refreshToken, expectedSid,
                jwt == null ? null : jwt.getClaimAsString("sid"));
        if (jwt != null) {
            accessTokenBlacklistService.revoke(jwt);
        }
        clearRefreshTokenCookie(response);
        return ApiResponse.ok(loggedOut);
    }

    @GetMapping("/me")
    public ApiResponse<String> currentUser(
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(jwt.getSubject());
    }

    private void setRefreshTokenCookie(
            HttpServletResponse response,
            String refreshToken) {
        ResponseCookie refreshTokenCookie = buildRefreshTokenCookie(
                refreshToken,
                refreshTokenTtlSeconds);
        response.addHeader(HttpHeaders.SET_COOKIE, refreshTokenCookie.toString());
    }

    private void clearRefreshTokenCookie(HttpServletResponse response) {
        ResponseCookie clearedCookie = buildRefreshTokenCookie("", 0);
        response.addHeader(HttpHeaders.SET_COOKIE, clearedCookie.toString());
    }

    private ResponseCookie buildRefreshTokenCookie(String value, long maxAgeSeconds) {
        return ResponseCookie
                .from(REFRESH_TOKEN_COOKIE, value)
                .httpOnly(true)
                .secure(refreshCookieSecure)
                .sameSite("Lax")
                .path("/api/v1/auth")
                .maxAge(maxAgeSeconds)
                .build();
    }
}
