package com.concordia.cloudcowork.core.identity.service;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccessTokenBlacklistServiceTest {

    private static final Instant NOW = Instant.parse("2026-09-22T12:00:00Z");

    @Test
    void storesTokenIdOnlyForItsRemainingLifetime() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        AccessTokenBlacklistService blacklistService = new AccessTokenBlacklistService(
                redisTemplate,
                Clock.fixed(NOW, ZoneOffset.UTC));
        Jwt jwt = jwt("token-id-1", NOW.plusSeconds(3_600));

        blacklistService.revoke(jwt);

        verify(valueOperations).set(
                "ccw:auth:access-token:blacklist:token-id-1",
                "1",
                Duration.ofHours(1));
    }

    @Test
    void doesNotStoreAlreadyExpiredToken() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        AccessTokenBlacklistService blacklistService = new AccessTokenBlacklistService(
                redisTemplate,
                Clock.fixed(NOW, ZoneOffset.UTC));

        blacklistService.revoke(jwt("expired-token", NOW));

        verify(valueOperations, never()).set(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(Duration.class));
    }

    @Test
    void reportsWhetherTokenIdIsRevoked() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.hasKey("ccw:auth:access-token:blacklist:revoked-id"))
                .thenReturn(true);
        AccessTokenBlacklistService blacklistService = new AccessTokenBlacklistService(
                redisTemplate,
                Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(blacklistService.isRevoked("revoked-id")).isTrue();
        assertThat(blacklistService.isRevoked(null)).isFalse();
    }

    private Jwt jwt(String tokenId, Instant expiresAt) {
        return Jwt.withTokenValue("access-token")
                .header("alg", "RS256")
                .subject("1001")
                .claim("jti", tokenId)
                .issuedAt(NOW.minusSeconds(60))
                .expiresAt(expiresAt)
                .build();
    }
}
