package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** 只操作独立的随机测试 key，不读取或消费用户的真实票据。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.cloud.nacos.discovery.enabled=false")
@ActiveProfiles("local")
@EnabledIfEnvironmentVariable(named = "COLLAB_REDIS_TEST", matches = "true")
class RedisTicketBasicsTest {
    @Autowired
    private StringRedisTemplate redis;

    @Test
    void localConfigurationConnectsToRedis() {
        try (var connection = redis.getConnectionFactory().getConnection()) {
            assertEquals("PONG", connection.ping());
        }
    }

    @Test
    void concurrentGetAndDeleteReturnsPayloadToOnlyOneCaller() throws Exception {
        String key = "ccw:test:ticket-basics:" + UUID.randomUUID();
        String payload = "example-ticket-data";
        try (var workers = Executors.newFixedThreadPool(8)) {
            redis.opsForValue().set(key, payload, Duration.ofSeconds(30));
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++) {
                results.add(workers.submit(() -> {
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test start timed out");
                    // GETDEL：读取与删除是一条命令，不能拆成 get() + delete()。
                    return redis.opsForValue().getAndDelete(key);
                }));
            }
            start.countDown();
            int winners = 0;
            for (Future<String> result : results) {
                String value = result.get(5, TimeUnit.SECONDS);
                if (value != null) {
                    assertEquals(payload, value);
                    winners++;
                }
            }
            assertEquals(1, winners);
            assertNull(redis.opsForValue().getAndDelete(key));
        } finally {
            redis.delete(key);
        }
    }
}
