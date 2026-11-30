package com.concordia.cloudcowork.core.document;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.service.impl.WsTicketServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "REDIS_LOCK_TEST_ADDRESS", matches = ".+")
class WsTicketRedisTest {
    @Test
    void realRedisStoresPayloadWithTtlAndExpiresAutomatically() throws Exception {
        URI uri = URI.create(System.getenv("REDIS_LOCK_TEST_ADDRESS"));
        var config = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        String password = System.getenv("REDIS_LOCK_TEST_PASSWORD");
        if (password != null && !password.isBlank()) config.setPassword(password);
        var factory = new LettuceConnectionFactory(config);
        String key = null;
        StringRedisTemplate redis = null;
        try {
            factory.afterPropertiesSet();
            factory.start();
            redis = new StringRedisTemplate(factory);
            var mapper = mock(DocumentMapper.class);
            when(mapper.findReadableTicketData(8L, 10L)).thenReturn(Optional.of(WsTicketServiceTest.data()));
            var service = new WsTicketServiceImpl(references(null, null, null, mapper), redis, JsonMapper.builder().build(),
                    Clock.systemUTC(), 2, "ws://127.0.0.1:8082/realtime");
            var result = service.issueTicket(8L, 10L, WsTicketServiceTest.request(), "11111111-1111-4111-8111-111111111111");
            key = WsTicketServiceImpl.redisKey(result.getWebSocketUrl().split("ticket=")[1]);
            assertNotNull(redis.opsForValue().get(key));
            Long ttl = redis.getExpire(key, TimeUnit.MILLISECONDS);
            assertNotNull(ttl);
            assertTrue(ttl > 0 && ttl <= 2000);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (Boolean.TRUE.equals(redis.hasKey(key)) && System.nanoTime() < deadline) Thread.sleep(50);
            assertNull(redis.opsForValue().get(key));
        } finally {
            // Only this test's randomly generated key is eligible for deletion.
            if (key != null && redis != null) redis.delete(key);
            factory.destroy();
        }
    }
}
