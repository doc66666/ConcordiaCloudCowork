package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.exception.LoginRateLimitExceededException;
import com.concordia.cloudcowork.core.identity.model.value.RedisPrefix;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class LoginRateLimiter {

    private static final String MAX_ATTEMPTS = "5";
    private static final String WINDOW_MILLIS = "600000";
    private static final RedisScript<List> LOGIN_RATE_LIMIT_SCRIPT =
            RedisScript.of(
                    new ClassPathResource("redis/fixed-window-rate-limit.lua"),
                    List.class);

    private final StringRedisTemplate stringRedisTemplate;

    public LoginRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public void checkAndRecordAttempt(String emailNormalized) {
        String key = RedisPrefix.LOGIN_PREFIX + emailNormalized;
        List<?> result = stringRedisTemplate.execute(
                LOGIN_RATE_LIMIT_SCRIPT,
                List.of(key),
                MAX_ATTEMPTS,
                WINDOW_MILLIS);

        if (result == null || result.isEmpty()) {
            throw new IllegalStateException("Redis login rate-limit script returned no result");
        }

        long allowed = ((Number) result.get(0)).longValue();
        if (allowed != 1L) {
            throw new LoginRateLimitExceededException();
        }
    }

    public void clear(String emailNormalized) {
        stringRedisTemplate.delete(RedisPrefix.LOGIN_PREFIX + emailNormalized);
    }
}
