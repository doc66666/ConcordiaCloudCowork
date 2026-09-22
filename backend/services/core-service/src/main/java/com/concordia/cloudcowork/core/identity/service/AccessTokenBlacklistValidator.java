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

    public AccessTokenBlacklistValidator(
            AccessTokenBlacklistService accessTokenBlacklistService) {
        this.accessTokenBlacklistService = accessTokenBlacklistService;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        String tokenId = jwt.getId();
        if (tokenId == null || tokenId.isBlank()) {
            return OAuth2TokenValidatorResult.failure(MISSING_TOKEN_ID);
        }
        if (accessTokenBlacklistService.isRevoked(tokenId)) {
            return OAuth2TokenValidatorResult.failure(REVOKED_TOKEN);
        }
        return OAuth2TokenValidatorResult.success();
    }
}
