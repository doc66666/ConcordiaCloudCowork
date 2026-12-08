package com.concordia.cloudcowork.core.shared.cache;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LookupCacheFailureTest {
    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    final RedisLookupCache cache = new RedisLookupCache(redis, JsonMapper.builder().build(),
            mock(PlatformTransactionManager.class), new LookupCachePolicy(30,10,5,2), mock(LookupBloomFilter.class));

    @Test void redisReadFailureChecksDatabaseRatherThanGrantingAccessOrReturningEmpty() {
        doThrow(new RedisConnectionFailureException("test offline")).when(redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertEquals(Optional.of("database"), cache.get("test", String.class, () -> Optional.of("database")));
        assertTrue(cache.get("test", String.class, Optional::empty).isEmpty());
    }

    @Test void unavailableResultDoesNotCatchDatabaseErrorAndRetryDatabaseTwice() {
        AtomicInteger calls = new AtomicInteger();
        var failure = new IllegalStateException("database error");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> cache.get("test", String.class, () -> {
            calls.incrementAndGet(); throw failure;
        })));
        assertEquals(1, calls.get());
    }

    @Test void postCommitCacheFailureDoesNotReportDatabaseRollbackAndTriesToEvict() {
        doThrow(new RedisConnectionFailureException("test offline")).when(redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertDoesNotThrow(() -> cache.refreshAfterCommit("test", () -> Optional.of("new")));
        verify(redis).delete("test");
    }

    @Test void typedKeysNormalizeEmailAndKeepDataAndRevisionInSameHashSlot() {
        assertEquals(LookupCacheKeys.userEmail(" A@Example.Test "), LookupCacheKeys.userEmail("a@example.test"));
        for (String key : List.of(LookupCacheKeys.user(1), LookupCacheKeys.workspace(1),
                LookupCacheKeys.member(1, 2), LookupCacheKeys.document(1), LookupCacheKeys.userEmail("{a}@test.test"))) {
            assertTrue(key.startsWith("ccw:lookup:v1:{"));
            assertEquals(key.indexOf('}'), key.lastIndexOf('}'));
            String tag = key.substring(key.indexOf('{') + 1, key.indexOf('}'));
            String versionKey = LookupCacheKeys.revision(key);
            assertEquals(tag, versionKey.substring(versionKey.indexOf('{') + 1, versionKey.indexOf('}')));
        }
        assertNotEquals(LookupCacheKeys.user(1), LookupCacheKeys.document(1));
        assertThrows(IllegalArgumentException.class, () -> new LookupCachePolicy(0,10,5,2));
    }

    @Test void bloomTransportFailureNeverClaimsThatAnExistingEntityIsAbsent() {
        doThrow(new RedisConnectionFailureException("test offline")).when(redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertFalse(new LookupBloomFilter(redis,true,"test").definitelyAbsent(LookupCacheKeys.document(1)));
    }
}
