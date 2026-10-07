package com.concordia.cloudcowork.core.shared.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** Cache-aside；无空值缓存，不缓存密码/令牌，也不替代数据库锁和约束。 */
@Service
public class RedisLookupCache implements LookupCache {
    private static final Logger log = LoggerFactory.getLogger(RedisLookupCache.class);
    private static final DefaultRedisScript<List> READ = new DefaultRedisScript<>("""
            return {redis.call('GET', KEYS[2]) or '', redis.call('GET', KEYS[1]) or ''}
            """, List.class);
    private static final DefaultRedisScript<Long> FILL = new DefaultRedisScript<>("""
            if (redis.call('GET', KEYS[2]) or '') ~= ARGV[1] then return 0 end
            return redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3], 'NX') and 1 or 0
            """, Long.class);
    private static final DefaultRedisScript<Long> BEGIN_REFRESH = new DefaultRedisScript<>("""
            redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[2])
            return redis.call('EXISTS', KEYS[1])
            """, Long.class);
    private static final DefaultRedisScript<Long> FINISH_REFRESH = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            if ARGV[2] == '' then return redis.call('DEL', KEYS[1]) end
            return redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3], 'XX') and 1 or 0
            """, Long.class);
    private static final DefaultRedisScript<Long> EVICT = new DefaultRedisScript<>("""
            redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[2])
            return redis.call('DEL', KEYS[1])
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Duration ttl;
    private final TransactionTemplate freshRead;

    public RedisLookupCache(StringRedisTemplate redis, ObjectMapper json,
            PlatformTransactionManager transactions,
            @Value("${app.lookup-cache.ttl-seconds:30}") long ttlSeconds) {
        if (ttlSeconds < 1 || ttlSeconds > 300) {
            throw new IllegalArgumentException("lookup cache TTL must be between 1 and 300 seconds");
        }
        this.redis = redis;
        this.json = json;
        this.ttl = Duration.ofSeconds(ttlSeconds);
        this.freshRead = new TransactionTemplate(transactions);
        this.freshRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.freshRead.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.freshRead.setReadOnly(true);
        this.freshRead.setTimeout(10);
    }

    @Override
    public <T> Optional<T> get(String key, Class<T> type, Supplier<Optional<T>> database) {
        long started = System.nanoTime();
        List<?> values;
        try {
            values = redis.execute(READ, keys(key));
            if (values != null && values.size() == 2) {
                String cached = (String) values.get(1);
                if (!cached.isEmpty()) return Optional.of(json.readValue(cached, type));
            }
        } catch (RuntimeException error) {
            // Redis 不可用或内容损坏时回源，不把缓存失败当成“用户有权限”。
            log.warn("Lookup cache read failed; checking database instead ({})", error.getClass().getSimpleName());
            return database.get();
        }
        if (values == null || values.size() != 2) return database.get();
        String revision = (String) values.get(0);
        Optional<T> result = database.get(); // 数据库异常必须原样抛出。
        if (result.isEmpty()) return result;
        // 立即序列化，防止调用方稍后 setRole / setToken 污染缓存内容。
        String payload = json.writeValueAsString(result.get());
        afterCommit(() -> {
            // revision 至少存活 2 TTL；过慢的加载不回填，避免 revision 过期后的 ABA。
            if (System.nanoTime() - started >= ttl.toNanos()) return;
            try {
                redis.execute(FILL, keys(key), revision, payload, Long.toString(ttl.toMillis()));
            } catch (RuntimeException error) {
                log.warn("Lookup cache fill failed ({})", error.getClass().getSimpleName());
            }
        });
        // 不把 MyBatis 一级缓存中的可变实体直接交给调用方修改。
        return Optional.of(json.readValue(payload, type));
    }

    @Override
    public <T> void refreshAfterCommit(String key, Supplier<Optional<T>> database) {
        refreshAllAfterCommit(List.of(key), present -> database.get()
                .map(value -> Map.of(key, value)).orElseGet(Map::of));
    }

    @Override
    public <T> void refreshAllAfterCommit(List<String> keys, Function<List<String>, Map<String, T>> database) {
        List<String> targets = List.copyOf(keys);
        afterCommit(() -> {
            String revision = UUID.randomUUID().toString();
            try {
                List<String> present = new ArrayList<>();
                for (String key : targets) {
                    Long exists = redis.execute(BEGIN_REFRESH, keys(key), revision,
                            Long.toString(ttl.multipliedBy(2).toMillis()));
                    if (Long.valueOf(1).equals(exists)) present.add(key);
                }
                // 即使没有数据缓存也更新短期 revision，拦住正在回填的旧查询；不预热数据。
                if (present.isEmpty()) return;
                // afterCommit 的旧事务资源可能尚未解绑，必须开新的只读事务查询最新提交值。
                Map<String, T> latest = freshRead.execute(status -> database.apply(List.copyOf(present)));
                if (latest == null) throw new IllegalStateException("Cache refresh loader returned null");
                for (String key : present) {
                    T value = latest.get(key);
                    String payload = value == null ? "" : json.writeValueAsString(value);
                    redis.execute(FINISH_REFRESH, keys(key), revision, payload, Long.toString(ttl.toMillis()));
                }
            } catch (RuntimeException error) {
                // DB 已提交，不能假装回滚；尽力清除旧值，并保留日志和短 TTL 兜底。
                handleWriteFailure(targets, error);
            }
        });
    }

    @Override
    public void evictAllAfterCommit(List<String> keys) {
        List<String> targets = List.copyOf(keys);
        afterCommit(() -> {
            String revision = UUID.randomUUID().toString();
            try {
                for (String key : targets) {
                    redis.execute(EVICT, keys(key), revision, Long.toString(ttl.multipliedBy(2).toMillis()));
                }
            } catch (RuntimeException error) { handleWriteFailure(targets, error); }
        });
    }

    private void handleWriteFailure(List<String> targets, RuntimeException error) {
        for (String key : targets) {
            try { redis.delete(key); } catch (RuntimeException ignored) { break; }
        }
        log.error("Database committed but lookup cache refresh failed; TTL bounds stale data ({})",
                error.getClass().getSimpleName());
    }

    private static List<String> keys(String key) { return List.of(key, LookupCacheKeys.revision(key)); }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { action.run(); }
        });
    }
}
