package com.concordia.cloudcowork.core.shared.cache;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** 查询结果的有效期；绝不能用于登录令牌、票据、锁或限流窗口。 */
@Component
public class LookupCachePolicy {
    private final long ttlMs, jitterMs, nullTtlMs, nullJitterMs;

    public LookupCachePolicy(@Value("${app.lookup-cache.ttl-seconds:30}") long ttl,
            @Value("${app.lookup-cache.jitter-seconds:10}") long jitter,
            @Value("${app.lookup-cache.null-ttl-seconds:5}") long nullTtl,
            @Value("${app.lookup-cache.null-jitter-seconds:2}") long nullJitter) {
        if (ttl < 1 || ttl > 300 || jitter < 0 || jitter > 60 || nullTtl < 1 || nullTtl > 10
                || nullJitter < 0 || nullJitter > 5 || nullTtl + nullJitter > ttl)
            throw new IllegalArgumentException("Invalid lookup cache TTL/jitter bounds");
        ttlMs = ttl * 1000; jitterMs = jitter * 1000;
        nullTtlMs = nullTtl * 1000; nullJitterMs = nullJitter * 1000;
    }
    public long ttlMillis(boolean missing) {
        return missing ? nullTtlMs + ThreadLocalRandom.current().nextLong(nullJitterMs + 1)
                : ttlMs + ThreadLocalRandom.current().nextLong(jitterMs + 1);
    }
    public Duration maxTtl() { return Duration.ofMillis(ttlMs + jitterMs); }
}
