package com.concordia.cloudcowork.core.shared.cache;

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

@EnabledIfEnvironmentVariable(named="REDIS_LOCK_TEST_ADDRESS",matches=".+")
class LookupBloomRedisTest {
    static LettuceConnectionFactory factory;static StringRedisTemplate redis;
    LookupBloomFilter bloom;RedisLookupCache cache;String key;List<String> cleanup;
    @BeforeAll static void connect() {
        URI uri=URI.create(System.getenv("REDIS_LOCK_TEST_ADDRESS"));var c=new RedisStandaloneConfiguration(uri.getHost(),uri.getPort());
        c.setDatabase(Integer.parseInt(System.getenv().getOrDefault("REDIS_LOCK_TEST_DATABASE","0")));
        String pass=System.getenv("REDIS_LOCK_TEST_PASSWORD");if(pass!=null)c.setPassword(pass);
        factory=new LettuceConnectionFactory(c);factory.afterPropertiesSet();factory.start();redis=new StringRedisTemplate(factory);
    }
    @AfterAll static void disconnect(){if(factory!=null)factory.destroy();}
    @BeforeEach void setup(){
        String prefix="ccw:test:bloom:{"+UUID.randomUUID()+"}";bloom=new LookupBloomFilter(redis,true,prefix);
        key=prefix+":data";cleanup=new ArrayList<>(bloom.keys());cleanup.add(key);cleanup.add(LookupCacheKeys.revision(key));
        var tx=mock(PlatformTransactionManager.class);when(tx.getTransaction(any())).thenAnswer(c->new SimpleTransactionStatus());
        cache=new RedisLookupCache(redis,JsonMapper.builder().build(),tx,new LookupCachePolicy(30,10,5,2),bloom);
    }
    @AfterEach void clean(){TransactionSynchronizationManager.clear();redis.delete(cleanup);}
    @Test void coldAndPartiallyBuiltFilterNeverRejectsUnknownData(){
        assertFalse(bloom.definitelyAbsent(key));String gen=bloom.add(List.of("known"));
        assertFalse(bloom.definitelyAbsent(key));bloom.markReady(gen);
        assertTrue(bloom.definitelyAbsent(key));assertFalse(bloom.definitelyAbsent("known"));
        assertTrue(cache.get(key,String.class,()->{fail("Bloom rejected key must not touch DB");return Optional.empty();}).isEmpty());
        assertFalse(redis.hasKey(key),"Bloom negatives do not allocate attacker-controlled null keys");
    }
    @Test void falsePositiveFallsThroughOnceAndShortNullCacheStopsRepeatedSql(){
        // 一个已删除/回滚对象仍有 bit，稳定模拟 Bloom 的可能存在但 DB 实际为空。
        bloom.markReady(bloom.add(List.of(key)));AtomicInteger queries=new AtomicInteger();
        for(int i=0;i<3;i++)assertTrue(cache.get(key,String.class,()->{queries.incrementAndGet();return Optional.empty();}).isEmpty());
        assertEquals(1,queries.get());long ttl=redis.getExpire(key,TimeUnit.MILLISECONDS);assertTrue(ttl>0&&ttl<=7000);
        redis.delete(key);var error=new IllegalStateException("database down");
        assertSame(error,assertThrows(IllegalStateException.class,()->cache.get(key,String.class,()->{throw error;})));
        assertFalse(redis.hasKey(key));
    }
    @Test void createReplacesExistingNullAndRegistersIdentityOnlyBeforeCommit(){
        cache.get(key,String.class,Optional::empty);bloom.markReady(bloom.add(List.of()));assertTrue(bloom.definitelyAbsent(key));
        TransactionSynchronizationManager.initSynchronization();TransactionSynchronizationManager.setActualTransactionActive(true);
        cache.refreshAfterCommit(key,()->Optional.of("created"));assertTrue(bloom.definitelyAbsent(key));
        var callbacks=TransactionSynchronizationManager.getSynchronizations();callbacks.forEach(s->s.beforeCommit(false));
        assertFalse(bloom.definitelyAbsent(key));TransactionSynchronizationManager.clear();callbacks.forEach(s->s.afterCommit());
        assertEquals("created",cache.get(key,String.class,()->{fail("must hit refreshed value");return Optional.empty();}).orElseThrow());
    }
    @Test void missingBitmapOrGenerationDisablesNegativesUntilCompleteRebuild(){
        String old=bloom.add(List.of(key));bloom.markReady(old);redis.delete(bloom.keys().get(0));
        assertFalse(bloom.definitelyAbsent("unknown"));String replacement=bloom.add(List.of());assertNotEquals(old,replacement);
        assertFalse(bloom.definitelyAbsent(key));assertThrows(IllegalStateException.class,()->bloom.markReady(old));
        bloom.add(List.of(key));bloom.markReady(replacement);assertFalse(bloom.definitelyAbsent(key));
        redis.delete(bloom.keys().get(1));assertFalse(bloom.definitelyAbsent("unknown"));
    }
    @Test void malformedBitmapLengthIsResetBeforePublishingAnotherGeneration(){
        String old=bloom.add(List.of(key));bloom.markReady(old);
        redis.opsForValue().setBit(bloom.keys().get(0),LookupBloomFilter.BITS+8,true);
        assertFalse(bloom.definitelyAbsent("unknown"));String replacement=bloom.add(List.of(key));
        assertNotEquals(old,replacement);assertEquals((long)LookupBloomFilter.BITS/8,redis.opsForValue().size(bloom.keys().get(0)));
        assertFalse(bloom.ready());bloom.markReady(replacement);assertFalse(bloom.definitelyAbsent(key));
    }
    @Test void aDelayedEmptyQueryCannotOverwriteAConcurrentCreate()throws Exception{
        var loaded=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var pending=executor.submit(()->cache.get(key,String.class,()->{loaded.countDown();try{assertTrue(release.await(5,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}return Optional.empty();}));
            try{assertTrue(loaded.await(5,TimeUnit.SECONDS));cache.refreshAfterCommit(key,()->Optional.of("created"));}finally{release.countDown();}
            pending.get(5,TimeUnit.SECONDS);
        }
        assertFalse(redis.hasKey(key));assertEquals("created",cache.get(key,String.class,()->Optional.of("created")).orElseThrow());
    }
    @Test void instancesUseTheSameRedisBitsAndRollbackCannotCauseFalseNegatives(){
        bloom.markReady(bloom.add(List.of(key)));var other=new LookupBloomFilter(redis,true,key.substring(0,key.length()-5));
        assertFalse(other.definitelyAbsent(key));assertTrue(other.definitelyAbsent("missing"));
        // 即使 beforeCommit 后 SQL 最终回滚，额外的 bit 只导致回源，不能授予权限。
        other.registerBeforeCommit(List.of("rolled-back"));assertFalse(bloom.definitelyAbsent("rolled-back"));
    }
}
