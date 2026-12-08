package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "REDIS_LOCK_TEST_ADDRESS", matches = ".+")
class LookupCacheRedisTest {
    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    RedisLookupCache cache;
    String key;

    @BeforeAll static void connect() {
        URI uri = URI.create(System.getenv("REDIS_LOCK_TEST_ADDRESS"));
        var config = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        config.setDatabase(Integer.parseInt(System.getenv().getOrDefault("REDIS_LOCK_TEST_DATABASE", "0")));
        String password = System.getenv("REDIS_LOCK_TEST_PASSWORD");
        if (password != null && !password.isBlank()) config.setPassword(password);
        factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet(); factory.start();
        redis = new StringRedisTemplate(factory);
    }
    @AfterAll static void disconnect() { if (factory != null) factory.destroy(); }
    @BeforeEach void prepare() {
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        cache = new RedisLookupCache(redis, JsonMapper.builder().build(), tx, new LookupCachePolicy(30,10,5,2), mock(LookupBloomFilter.class));
        key = "ccw:test:lookup:{" + UUID.randomUUID() + "}:data";
    }
    @AfterEach void cleanup() {
        TransactionSynchronizationManager.clear();
        redis.delete(List.of(key, LookupCacheKeys.revision(key)));
    }

    @Test void hitDoesNotQueryDatabaseAndCachedSnapshotIsNotMutatedByCaller() {
        AtomicInteger queries = new AtomicInteger();
        Workspace result = cache.get(key, Workspace.class, () -> {
            queries.incrementAndGet(); return Optional.of(workspace("before"));
        }).orElseThrow();
        result.setName("caller mutation");
        assertEquals("before", cache.get(key, Workspace.class, () -> {
            fail("cache hit must not query database"); return Optional.empty();
        }).orElseThrow().getName());
        assertEquals(1, queries.get());
        assertTrue(redis.getExpire(key, TimeUnit.MILLISECONDS) > 0);
    }

    @Test void missesAreShortCachedButDatabaseErrorsAreNotCached() {
        assertTrue(cache.get(key, Workspace.class, Optional::empty).isEmpty());
        assertEquals("null", redis.opsForValue().get(key));
        assertTrue(redis.getExpire(key, TimeUnit.MILLISECONDS) <= 7000);
        assertTrue(cache.get(key, Workspace.class, () -> { fail("negative hit must not query DB"); return Optional.empty(); }).isEmpty());
        redis.delete(key);
        assertFalse(redis.hasKey(key));
        var error = new IllegalStateException("DB unavailable");
        assertSame(error, assertThrows(IllegalStateException.class,
                () -> cache.get(key, Workspace.class, () -> { throw error; })));
        assertFalse(redis.hasKey(key));
    }

    @Test void updateOnlyTouchesExistingEntryAndDeleteRemovesEntry() {
        cache.refreshAfterCommit(key, () -> { fail("absent entry must not be warmed"); return Optional.empty(); });
        assertFalse(redis.hasKey(key));
        cache.get(key, Workspace.class, () -> Optional.of(workspace("before")));
        cache.refreshAfterCommit(key, () -> Optional.of(workspace("after")));
        assertEquals("after", cached().getName());
        cache.refreshAfterCommit(key, Optional::empty);
        assertEquals("null", redis.opsForValue().get(key));
    }

    @Test void rolledBackWriteLeavesCacheUntouched() {
        cache.get(key, Workspace.class, () -> Optional.of(workspace("before")));
        begin();
        cache.refreshAfterCommit(key, () -> Optional.of(workspace("never committed")));
        assertEquals("before", cached().getName());
        // Rollback means afterCommit never runs.
        TransactionSynchronizationManager.clear();
        assertEquals("before", cached().getName());
    }

    @Test void transactionCommitRefreshesAndRollbackDoesNotPublishMiss() {
        begin();
        cache.get(key, Workspace.class, () -> Optional.of(workspace("rollback")));
        assertFalse(redis.hasKey(key));
        TransactionSynchronizationManager.clear();
        assertFalse(redis.hasKey(key));
        cache.get(key, Workspace.class, () -> Optional.of(workspace("before")));
        begin();
        cache.refreshAfterCommit(key, () -> Optional.of(workspace("committed")));
        assertEquals("before", cached().getName());
        commit();
        assertEquals("committed", cached().getName());
    }

    @Test void slowMissCannotRefillOldValueAfterConcurrentWriteEvenWhenEntryWasAbsent() throws Exception {
        var loaded = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> read = workers.submit(() -> cache.get(key, Workspace.class, () -> {
                loaded.countDown(); await(release); return Optional.of(workspace("old"));
            }));
            try {
                assertTrue(loaded.await(5, TimeUnit.SECONDS));
                cache.refreshAfterCommit(key, () -> Optional.of(workspace("new")));
            } finally { release.countDown(); }
            read.get(5, TimeUnit.SECONDS);
        }
        assertFalse(redis.hasKey(key), "old in-flight result must not repopulate cache");
        assertEquals("new", cache.get(key, Workspace.class, () -> Optional.of(workspace("new"))).orElseThrow().getName());
    }

    @Test void olderRefreshCannotOverwriteLaterRefresh() throws Exception {
        cache.get(key, Workspace.class, () -> Optional.of(workspace("before")));
        var loaded = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> old = workers.submit(() -> cache.refreshAfterCommit(key, () -> {
                loaded.countDown(); await(release); return Optional.of(workspace("older"));
            }));
            try {
                assertTrue(loaded.await(5, TimeUnit.SECONDS));
                cache.refreshAfterCommit(key, () -> Optional.of(workspace("latest")));
            } finally { release.countDown(); }
            old.get(5, TimeUnit.SECONDS);
        }
        assertEquals("latest", cached().getName());
    }

    @Test void expiredEntryIsReloaded() throws Exception {
        cache.get(key, Workspace.class, () -> Optional.of(workspace("before")));
        redis.expire(key, java.time.Duration.ofMillis(40));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Boolean.TRUE.equals(redis.hasKey(key)) && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals("after", cache.get(key, Workspace.class, () -> Optional.of(workspace("after"))).orElseThrow().getName());
    }

    @Test void corruptEntryFallsBackToDatabase() {
        redis.opsForValue().set(key, "not json", java.time.Duration.ofSeconds(5));
        assertEquals("database", cache.get(key, Workspace.class,
                () -> Optional.of(workspace("database"))).orElseThrow().getName());
    }

    private Workspace cached() { return JsonMapper.builder().build().readValue(redis.opsForValue().get(key), Workspace.class); }
    static Workspace workspace(String name) { var value = new Workspace(); value.setId(7L); value.setName(name); return value; }
    private static void begin() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }
    private static void commit() {
        var callbacks = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clear();
        callbacks.forEach(s -> s.afterCommit());
    }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
    }
}
