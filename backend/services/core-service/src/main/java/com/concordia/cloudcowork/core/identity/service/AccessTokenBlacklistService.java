package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.model.value.RedisPrefix;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

@Service
public class AccessTokenBlacklistService {

    private final StringRedisTemplate stringRedisTemplate;
    private final Clock clock;

    public AccessTokenBlacklistService(
            StringRedisTemplate stringRedisTemplate,
            Clock clock) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.clock = clock;
    }

    public void revoke(Jwt jwt) {
        String tokenId = jwt.getId();
        Instant expiresAt = jwt.getExpiresAt();
        if (tokenId == null || tokenId.isBlank() || expiresAt == null) {
            throw new IllegalArgumentException(
                    "The access token must contain jti and exp claims");
        }

        Duration remainingLifetime = Duration.between(clock.instant(), expiresAt);
        if (remainingLifetime.isNegative() || remainingLifetime.isZero()) {
            return;
        }

        stringRedisTemplate.opsForValue().set(
                redisKey(tokenId),
                "1",
                remainingLifetime);
    }

    public boolean isRevoked(String tokenId) {
        if (tokenId == null || tokenId.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(redisKey(tokenId)));
    }

    private String redisKey(String tokenId) {
        return RedisPrefix.ACCESS_TOKEN_BLACKLIST_PREFIX + tokenId;
    }
}
