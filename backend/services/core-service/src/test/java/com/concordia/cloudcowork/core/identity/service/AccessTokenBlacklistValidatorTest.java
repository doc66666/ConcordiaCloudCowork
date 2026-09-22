package com.concordia.cloudcowork.core.identity.service;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccessTokenBlacklistValidatorTest {

    @Test
    void rejectsRevokedToken() {
        AccessTokenBlacklistService blacklistService =
                mock(AccessTokenBlacklistService.class);
        when(blacklistService.isRevoked("revoked-id")).thenReturn(true);
        AccessTokenBlacklistValidator validator =
                new AccessTokenBlacklistValidator(blacklistService);

        OAuth2TokenValidatorResult result = validator.validate(jwt("revoked-id"));

        assertThat(result.hasErrors()).isTrue();
    }

    @Test
    void acceptsTokenThatIsNotRevoked() {
        AccessTokenBlacklistService blacklistService =
                mock(AccessTokenBlacklistService.class);
        AccessTokenBlacklistValidator validator =
                new AccessTokenBlacklistValidator(blacklistService);

        OAuth2TokenValidatorResult result = validator.validate(jwt("active-id"));

        assertThat(result.hasErrors()).isFalse();
    }

    @Test
    void rejectsTokenWithoutTokenId() {
        AccessTokenBlacklistValidator validator =
                new AccessTokenBlacklistValidator(
                        mock(AccessTokenBlacklistService.class));

        OAuth2TokenValidatorResult result = validator.validate(jwt(null));

        assertThat(result.hasErrors()).isTrue();
    }

    private Jwt jwt(String tokenId) {
        Jwt.Builder jwtBuilder = Jwt.withTokenValue("access-token")
                .header("alg", "RS256")
                .subject("1001")
                .issuedAt(Instant.parse("2026-09-22T12:00:00Z"))
                .expiresAt(Instant.parse("2026-09-23T12:00:00Z"));
        if (tokenId != null) {
            jwtBuilder.claim("jti", tokenId);
        }
        return jwtBuilder.build();
    }
}
