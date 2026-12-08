package com.concordia.cloudcowork.core.shared.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Redis 原生 bitmap 布隆过滤器：2^21 bits=256KiB，7 次 hash；不需要 RedisBloom 模块。 */
@Component
public class LookupBloomFilter {
    static final int BITS = 1 << 21, HASHES = 7;
    private static final Logger log = LoggerFactory.getLogger(LookupBloomFilter.class);
    private static final DefaultRedisScript<String> ADD = new DefaultRedisScript<>("""
        if redis.call('STRLEN', KEYS[1]) ~= tonumber(ARGV[2]) or redis.call('EXISTS', KEYS[2]) == 0 then
            redis.call('DEL', KEYS[3])
            if redis.call('STRLEN', KEYS[1]) ~= tonumber(ARGV[2]) then redis.call('DEL', KEYS[1]) end
            redis.call('SETBIT', KEYS[1], tonumber(ARGV[2])*8-1, 0)
            redis.call('SET', KEYS[2], ARGV[1])
        end
        for i=3,#ARGV do redis.call('SETBIT', KEYS[1], ARGV[i], 1) end
        return redis.call('GET', KEYS[2])
        """, String.class);
    private static final DefaultRedisScript<Long> CHECK = new DefaultRedisScript<>("""
        if redis.call('STRLEN', KEYS[1]) ~= tonumber(ARGV[1]) then return -1 end
        local generation = redis.call('GET', KEYS[2])
        if not generation or redis.call('GET', KEYS[3]) ~= generation then return -1 end
        for i=2,#ARGV do if redis.call('GETBIT', KEYS[1], ARGV[i]) == 0 then return 0 end end
        return 1
        """, Long.class);
    private static final DefaultRedisScript<Long> READY = new DefaultRedisScript<>("""
        if redis.call('STRLEN', KEYS[1]) ~= tonumber(ARGV[2]) or redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
        redis.call('SET', KEYS[3], ARGV[1])
        return 1
        """, Long.class);
    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final List<String> keys;

    @Autowired
    public LookupBloomFilter(StringRedisTemplate redis, @Value("${app.lookup-cache.bloom-enabled:true}") boolean enabled) {
        this(redis, enabled, LookupCacheKeys.bloomPrefix());
    }
    LookupBloomFilter(StringRedisTemplate redis, boolean enabled, String prefix) {
        this.redis = redis; this.enabled = enabled;
        keys = List.of(prefix + ":bits", prefix + ":generation", prefix + ":ready");
    }
    public boolean enabled() { return enabled; }
    List<String> keys() { return keys; }
    public boolean definitelyAbsent(String key) {
        if (!enabled) return false;
        try {
            List<String> args = new ArrayList<>(); args.add(Integer.toString(BITS / 8)); args.addAll(positions(key));
            return Long.valueOf(0).equals(redis.execute(CHECK, keys, args.toArray()));
        } catch (RuntimeException e) {
            log.warn("Lookup Bloom unavailable; using normal lookup ({})", e.getClass().getSimpleName());
            return false;
        }
    }
    /** 失败必须使尚未提交的写事务回滚；不能提交一个会被完整目录错误拒绝的新对象。 */
    public void registerBeforeCommit(List<String> identities) {
        if (!enabled || identities.isEmpty()) return;
        List<String> copy = List.copyOf(identities);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) { add(copy); return; }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) { add(copy); }
        });
    }
    String add(List<String> identities) {
        String generation = null;
        // 分段控制单次 Lua 的参数和执行时间，不随文件树大小无限增长。
        for (int from = 0; from < Math.max(1, identities.size()); from += 250) {
            List<String> args = new ArrayList<>(List.of(UUID.randomUUID().toString(), Integer.toString(BITS / 8)));
            identities.subList(from, Math.min(from + 250, identities.size())).forEach(id -> args.addAll(positions(id)));
            generation = Objects.requireNonNull(redis.execute(ADD, keys, args.toArray()), "Bloom write not acknowledged");
        }
        return generation;
    }
    boolean ready() {
        // 空的 identity 也不特殊处理；-1 是未就绪，0/1 都证明目录可用。
        try { return Long.valueOf(1).equals(redis.execute(CHECK, keys, Integer.toString(BITS / 8))); }
        catch (RuntimeException e) { return false; }
    }
    void invalidateReady() { redis.delete(keys.get(2)); }
    void markReady(String generation) {
        if (!Long.valueOf(1).equals(redis.execute(READY, keys, generation, Integer.toString(BITS / 8))))
            throw new IllegalStateException("Bloom generation changed while warming");
    }
    static List<String> positions(String value) {
        try {
            ByteBuffer hash = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
            long first = hash.getLong(), step = hash.getLong() | 1L;
            List<String> positions = new ArrayList<>(HASHES);
            for (int i = 0; i < HASHES; i++) positions.add(Long.toString((first + i * step) & (BITS - 1)));
            return positions;
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
