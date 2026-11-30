package com.concordia.cloudcowork.core.identity.service;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component
public class AccessTokenBlacklistValidator implements OAuth2TokenValidator<Jwt> {

    private static final OAuth2Error MISSING_TOKEN_ID = new OAuth2Error(
            "invalid_token",
            "The access token does not contain a jti claim",
            null);
    private static final OAuth2Error REVOKED_TOKEN = new OAuth2Error(
            "invalid_token",
            "The access token has been revoked",
            null);

    private final AccessTokenBlacklistService accessTokenBlacklistService;
    private final LoginSessionService loginSessions;

    public AccessTokenBlacklistValidator(
            AccessTokenBlacklistService accessTokenBlacklistService, LoginSessionService loginSessions) {
        this.accessTokenBlacklistService = accessTokenBlacklistService;
        this.loginSessions = loginSessions;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        try { return validateAvailable(jwt); }
        catch (com.concordia.cloudcowork.core.identity.exception.SessionStateUnavailableException | org.springframework.dao.DataAccessException e) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("auth_state_unavailable", "Authentication state temporarily unavailable", null));
        }
    }

    private OAuth2TokenValidatorResult validateAvailable(Jwt jwt) {
        String tokenId = jwt.getId();
        if (tokenId == null || tokenId.isBlank()) {
            return OAuth2TokenValidatorResult.failure(MISSING_TOKEN_ID);
        }
        if (accessTokenBlacklistService.isRevoked(tokenId)) {
            return OAuth2TokenValidatorResult.failure(REVOKED_TOKEN);
        }
        long userId;
        try { userId = Long.parseLong(jwt.getSubject()); } catch (RuntimeException e) { return OAuth2TokenValidatorResult.failure(REVOKED_TOKEN); }
        if (!loginSessions.isActive(jwt.getClaimAsString("sid"), userId)) return OAuth2TokenValidatorResult.failure(REVOKED_TOKEN);
        return OAuth2TokenValidatorResult.success();
    }
}
