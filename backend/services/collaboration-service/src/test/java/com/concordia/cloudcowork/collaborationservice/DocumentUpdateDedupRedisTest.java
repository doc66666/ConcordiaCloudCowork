package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 执行真实资源脚本，只访问带随机环境前缀的测试 key。新追加契约的断言尚待统一测试阶段验证。 */
@EnabledIfEnvironmentVariable(named = "COLLAB_LOG_TEST_REDIS_ADDRESS", matches = ".+")
class DocumentUpdateDedupRedisTest {
    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    static DefaultRedisScript<List> script;
    static final String CLIENT = "123e4567-e89b-12d3-a456-426614174000";
    static final String HASH = "a".repeat(64);
    static final String FIELD = CLIENT + ":7";
    List<String> keys;
    String baselineHead;

    @BeforeAll static void connect() {
        var address = URI.create(System.getenv("COLLAB_LOG_TEST_REDIS_ADDRESS"));
        assertTrue(List.of("127.0.0.1", "localhost").contains(address.getHost()), "Use a local test Redis");
        var config = new RedisStandaloneConfiguration(address.getHost(), address.getPort());
        String password = System.getenv("COLLAB_LOG_TEST_REDIS_PASSWORD");
        if (password != null && !password.isBlank()) config.setPassword(password);
        factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet(); factory.start();
        redis = new StringRedisTemplate(factory);
        script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/append-document-update.lua"));
        script.setResultType(List.class);
    }

    @AfterAll static void disconnect() { if (factory != null) factory.destroy(); }

    @BeforeEach void fixture() {
        var names = new DocumentUpdateLogKeys("test-" + UUID.randomUUID().toString().substring(0, 16));
        keys = List.of(names.updates(10), names.head(10), names.dedup(10), names.generation(10), names.agentEditLease(10));
        redis.opsForValue().set(keys.get(3),"test-generation",Duration.ofMinutes(2));
        baselineHead = "1000";
        // 模拟已初始化的历史文档；脚本禁止在 head>0、Stream 消失时盲目继续追加。
        raw("XADD", keys.get(0), "1000-0", "serverSeq", "1000", "fixture", "baseline");
        redis.expire(keys.get(0), Duration.ofMinutes(2));
        redis.opsForValue().set(keys.get(1), baselineHead, Duration.ofMinutes(2));
    }

    @AfterEach void cleanup() { if (keys != null) redis.delete(keys); }

    @Test void newIdentityAppendsOnceAndRecordsAllocatedSequence() {
        assertEquals(List.of("APPENDED", "1001"), execute(HASH));
        assertEquals("1001", redis.opsForValue().get(keys.get(1)));
        assertEquals("1001:" + HASH, redis.opsForHash().get(keys.get(2), FIELD));
        assertEquals(2L, redis.opsForStream().size(keys.get(0)));
        assertEquals(List.of("DUPLICATE", "1001"), execute(HASH));
        assertEquals(2L, redis.opsForStream().size(keys.get(0)));
    }

    @Test void identicalRetryReturnsOriginalSequenceWithoutChangingHistory() {
        store("104:" + HASH);
        assertEquals(List.of("DUPLICATE", "104"), execute(HASH));
        assertEquals(List.of("DUPLICATE", "104"), execute(HASH));
        assertUnchanged("104:" + HASH);
    }

    @Test void changedContentCannotReuseIdentityOrReplaceOriginalHash() {
        store("104:" + HASH);
        assertEquals(List.of("CONFLICT", "104"), execute("b".repeat(64)));
        assertUnchanged("104:" + HASH);
    }

    @Test void corruptDedupRecordFailsClosedRatherThanTreatingUpdateAsNew() {
        for (String bad : List.of("", "104", "0:" + HASH, "104:abc", "104:" + "G".repeat(64), "broken:" + HASH)) {
            store(bad);
            assertEquals(List.of("CORRUPT"), execute(HASH));
            assertUnchanged(bad);
        }
    }

    @Test void longSequenceIsReturnedExactlyBeyondLuaDoublePrecision() {
        baselineHead = "9007199254740993";
        raw("XSETID", keys.get(0), baselineHead + "-0");
        redis.opsForValue().set(keys.get(1), baselineHead, Duration.ofMinutes(2));
        String original = "9007199254740993:" + HASH;
        store(original);
        assertEquals(List.of("DUPLICATE", "9007199254740993"), execute(HASH));
        assertEquals(List.of("CONFLICT", "9007199254740993"), execute("b".repeat(64)));
        assertUnchanged(original);
    }

    private void store(String value) {
        redis.opsForHash().put(keys.get(2), FIELD, value);
        redis.expire(keys.get(2), Duration.ofMinutes(2));
    }

    private List<?> execute(String hash) {
        // 此夹具仅用 ASCII；Java 在线调用的任意二进制序列化另在完整需求测试阶段覆盖。
        return redis.execute(script, keys, CLIENT, "7", hash, "fixture-payload", "test-generation", "", "");
    }

    private void assertUnchanged(String value) {
        assertEquals(baselineHead, redis.opsForValue().get(keys.get(1)));
        assertEquals(value, redis.opsForHash().get(keys.get(2), FIELD));
        assertEquals(1L, redis.opsForHash().size(keys.get(2)));
        assertEquals(1L, redis.opsForStream().size(keys.get(0)));
    }

    private Object raw(String command, String... arguments) {
        byte[][] encoded = java.util.Arrays.stream(arguments)
                .map(value -> value.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
        return redis.execute((RedisCallback<Object>) connection -> connection.execute(command, encoded));
    }
}
