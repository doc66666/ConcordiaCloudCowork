package com.concordia.cloudcowork.core.shared.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class RedissonConfigTest {
    @Test
    void reusesBootConnectionSettingsAndWatchdogTimeout() {
        var redis = new DataRedisProperties();
        redis.setHost("localhost");
        redis.setPort(16379);
        redis.setDatabase(3);
        redis.setUsername("test-user");
        redis.setPassword("test-password");
        redis.setTimeout(Duration.ofSeconds(2));
        redis.setConnectTimeout(Duration.ofSeconds(3));
        var config = new RedissonConfig().buildConfig(redis, 30000);
        var server = config.useSingleServer();
        assertEquals("redis://localhost:16379", server.getAddress());
        assertEquals(3, server.getDatabase());
        assertEquals("test-user", config.getUsername());
        assertEquals("test-password", config.getPassword());
        assertEquals(2000, server.getTimeout());
        assertEquals(3000, server.getConnectTimeout());
        assertEquals(30000, config.getLockWatchdogTimeout());
    }

    @Test
    void rejectsUnsupportedUrlRatherThanConnectingToAnotherRedis() {
        var redis = new DataRedisProperties();
        redis.setUrl("redis://example:6379");
        assertThrows(IllegalArgumentException.class, () -> new RedissonConfig().buildConfig(redis, 30000));
    }

    @Test
    void rejectsNonPositiveWatchdogTimeout() {
        assertThrows(IllegalArgumentException.class,
                () -> new RedissonConfig().buildConfig(new DataRedisProperties(), 0));
    }
}
