package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateAvailable;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;

/** 提示唤醒是默认延迟优化；可关闭。通知不是日志，丢失任何提示仍由轮询补齐。 */
@Component
@ConditionalOnProperty(prefix="app.document-log", name={"enabled", "wakeup-enabled"}, havingValue="true")
public class DocumentUpdateNotifier implements org.springframework.context.SmartLifecycle {
    private final String origin = UUID.randomUUID().toString();
    private final RedisTemplate<String, byte[]> redis;
    private final ApplicationEventPublisher events;
    private final String topic;
    private final RedisMessageListenerContainer listener = new RedisMessageListenerContainer();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64), r -> new Thread(r, "document-wakeup"));
    private final ExecutorService subscription = Executors.newSingleThreadExecutor(r -> new Thread(r, "document-wakeup-subscribe"));
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "document-wakeup-coalesce"));
    // Boolean=true 还需要通知远端；远端收到的提示绝不再次发布，避免广播回环。
    private final Map<Long, Boolean> pending = new LinkedHashMap<>();
    private ScheduledFuture<?> flushTask;
    @org.springframework.beans.factory.annotation.Value("${app.document-log.wakeup-coalesce-ms:10}")
    private long coalesceMs=10;
    private static final int MAX_PENDING_DOCUMENTS=1024;
    private static final int MAX_DOCUMENTS_PER_FLUSH=64;

    public DocumentUpdateNotifier(@Qualifier("documentLogRedisTemplate") RedisTemplate<String, byte[]> redis,
            @Qualifier("documentLogRedisConnectionFactory") LettuceConnectionFactory factory,
            DocumentUpdateLogKeys keys, ApplicationEventPublisher events) {
        this.redis=redis; this.events=events; this.topic=keys.wakeupTopic();
        listener.setConnectionFactory(factory);
        // Losing a callback is just a missed hint. Never run callbacks on I/O threads on rejection.
        listener.setTaskExecutor(task -> { try { workers.execute(task); } catch (RejectedExecutionException ignored) { } });
        listener.setSubscriptionExecutor(subscription);
        listener.addMessageListener((message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            if (body.length() > 64) return;
            String[] parts = body.split(":", 2);
            if (parts.length != 2 || parts[0].equals(origin)) return;
            try { long id=Long.parseLong(parts[1]); if(id>0) enqueue(id,false); }
            catch (RuntimeException ignored) { }
        }, new ChannelTopic(topic));
    }
    @Override public synchronized void start() {
        if(flushTask!=null) return;
        if(coalesceMs<1 || coalesceMs>100) throw new IllegalArgumentException("Wakeup coalescing must be 1..100ms");
        listener.afterPropertiesSet(); listener.start();
        flushTask=timer.scheduleWithFixedDelay(this::flush,coalesceMs,coalesceMs,TimeUnit.MILLISECONDS);
    }
    @Override public boolean isRunning() { return listener.isRunning(); }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
    @Override public synchronized void stop() {
        if(flushTask!=null) { flushTask.cancel(false); flushTask=null; }
        listener.stop();
        synchronized(pending) { pending.clear(); }
    }
    public void appended(long documentId) {
        // Only after successful append, including deduplicated retries. Hints never affect acceptance.
        enqueue(documentId,true);
    }
    private void enqueue(long documentId,boolean remote) {
        synchronized(pending) {
            if(!pending.containsKey(documentId) && pending.size()>=MAX_PENDING_DOCUMENTS) return;
            pending.merge(documentId,remote,(old,next)->old || next);
        }
    }
    private void flush() {
        var batch=new LinkedHashMap<Long,Boolean>();
        synchronized(pending) {
            var it=pending.entrySet().iterator();
            while(it.hasNext() && batch.size()<MAX_DOCUMENTS_PER_FLUSH) {
                var item=it.next(); batch.put(item.getKey(),item.getValue()); it.remove();
            }
        }
        batch.forEach((documentId,remote)->{
            try { events.publishEvent(new DocumentUpdateAvailable(documentId)); } catch(RuntimeException ignored) { }
            if(remote) try { workers.execute(()->{
                try { redis.convertAndSend(topic,(origin+":"+documentId).getBytes(StandardCharsets.UTF_8)); }
                catch(RuntimeException ignored) { /* Polling recovers missed notifications. */ }
            }); } catch(RejectedExecutionException ignored) { }
        });
    }
    @PreDestroy public void close() {
        stop();
        try { listener.destroy(); } catch (Exception ignored) { }
        timer.shutdownNow(); workers.shutdownNow(); subscription.shutdownNow();
    }
}
