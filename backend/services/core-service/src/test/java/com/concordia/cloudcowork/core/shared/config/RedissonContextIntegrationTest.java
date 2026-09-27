package com.concordia.cloudcowork.core.shared.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "REDIS_LOCK_TEST_ADDRESS", matches = ".+")
class RedissonContextIntegrationTest {
    @Test
    void bootTemplateAndRedissonCoexistAndClientShutsDownWithContext() {
        URI address = URI.create(System.getenv("REDIS_LOCK_TEST_ADDRESS"));
        var clientReference = new AtomicReference<RedissonClient>();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                .withUserConfiguration(RedissonConfig.class)
                .withPropertyValues("spring.data.redis.host=" + address.getHost(),
                        "spring.data.redis.port=" + address.getPort(),
                        "spring.data.redis.password=" + System.getenv("REDIS_LOCK_TEST_PASSWORD"),
                        "spring.data.redis.connect-timeout=2s", "spring.data.redis.timeout=2s")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(RedissonClient.class)
                            .hasSingleBean(StringRedisTemplate.class);
                    assertThat(context.getBean(RedisConnectionFactory.class)).isInstanceOf(LettuceConnectionFactory.class);
                    var template = context.getBean(StringRedisTemplate.class);
                    try (var connection = template.getConnectionFactory().getConnection()) {
                        assertThat(connection.ping()).isEqualTo("PONG");
                    }
                    var client = context.getBean(RedissonClient.class);
                    clientReference.set(client);
                    var lock = client.getLock("ccw:test:context-lock:" + UUID.randomUUID());
                    assertThat(lock.tryLock(1, TimeUnit.SECONDS)).isTrue();
                    lock.unlock();
                });
        assertThat(clientReference.get().isShutdown()).isTrue();
    }
}
