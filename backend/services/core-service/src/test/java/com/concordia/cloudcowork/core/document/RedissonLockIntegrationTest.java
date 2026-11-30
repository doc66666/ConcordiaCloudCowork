package com.concordia.cloudcowork.core.document;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 两个独立客户端模拟两个应用实例；只使用随机 test 键，不清空 Redis。 */
@EnabledIfEnvironmentVariable(named = "REDIS_LOCK_TEST_ADDRESS", matches = ".+")
class RedissonLockIntegrationTest {
    private static RedissonClient first;
    private static RedissonClient second;

    @BeforeAll
    static void connect() {
        first = client();
        try {
            second = client();
        } catch (RuntimeException e) {
            first.shutdown();
            throw e;
        }
    }

    private static RedissonClient client() {
        var config = new Config();
        // 缩短测试租期，让真实续租验证几秒内完成；生产配置是 30 秒。
        config.setLockWatchdogTimeout(1500);
        config.setNettyThreads(2);
        config.setThreads(2);
        config.setPassword(System.getenv("REDIS_LOCK_TEST_PASSWORD"));
        config.useSingleServer().setAddress(System.getenv("REDIS_LOCK_TEST_ADDRESS"))
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1).setSubscriptionConnectionPoolSize(2);
        return Redisson.create(config);
    }

    @AfterAll
    static void close() {
        if (second != null) second.shutdown();
        if (first != null) first.shutdown();
    }

    @Test
    void sameKeyExcludesOtherClientAndReleaseAllowsNextOwner() throws Exception {
        String key = "ccw:test:tree-lock:" + UUID.randomUUID();
        RLock owner = first.getLock(key);
        RLock contender = second.getLock(key);
        assertTrue(owner.tryLock(1, TimeUnit.SECONDS));
        try {
            assertFalse(contender.tryLock(150, TimeUnit.MILLISECONDS));
            assertThrows(IllegalMonitorStateException.class, contender::unlock);
            assertTrue(owner.isHeldByCurrentThread());
        } finally {
            owner.unlock();
        }
        assertTrue(contender.tryLock(1, TimeUnit.SECONDS));
        contender.unlock();
    }

    @Test
    void differentKeysDoNotBlockEachOther() throws Exception {
        String prefix = "ccw:test:tree-lock:" + UUID.randomUUID();
        RLock a = first.getLock(prefix + ":workspace-a");
        RLock b = second.getLock(prefix + ":workspace-b");
        assertTrue(a.tryLock(1, TimeUnit.SECONDS));
        try {
            assertTrue(b.tryLock(100, TimeUnit.MILLISECONDS));
            b.unlock();
        } finally {
            a.unlock();
        }
    }

    @Test
    void watchdogKeepsLockBeyondInitialTtl() throws Exception {
        String key = "ccw:test:tree-lock:" + UUID.randomUUID();
        RLock owner = first.getLock(key);
        RLock contender = second.getLock(key);
        assertTrue(owner.tryLock(1, TimeUnit.SECONDS));
        try {
            Thread.sleep(3200); // 超过两个初始租期；若无续租，竞争者此时会拿到锁。
            assertTrue(owner.isHeldByCurrentThread());
            assertFalse(contender.tryLock(100, TimeUnit.MILLISECONDS));
        } finally {
            if (owner.isHeldByCurrentThread()) owner.unlock();
            if (contender.isHeldByCurrentThread()) contender.unlock();
        }
    }
}
