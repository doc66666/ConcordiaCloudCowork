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
import java.util.concurrent.*;

/** Experimental, opt-in latency optimization. Losing any/all hints is safe: polling remains enabled. */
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
            try { long id=Long.parseLong(parts[1]); if(id>0) events.publishEvent(new DocumentUpdateAvailable(id)); }
            catch (RuntimeException ignored) { }
        }, new ChannelTopic(topic));
    }
    @Override public void start() { listener.afterPropertiesSet(); listener.start(); }
    @Override public boolean isRunning() { return listener.isRunning(); }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
    @Override public void stop() { listener.stop(); }
    public void appended(long documentId) {
        // Only after successful append, including deduplicated retries. Hints never affect acceptance.
        try { events.publishEvent(new DocumentUpdateAvailable(documentId)); } catch (RuntimeException ignored) { }
        try { workers.execute(() -> {
            try { redis.convertAndSend(topic, (origin+":"+documentId).getBytes(StandardCharsets.UTF_8)); }
            catch (RuntimeException ignored) { /* Polling recovers missed notifications. */ }
        }); } catch (RejectedExecutionException ignored) { }
    }
    @PreDestroy public void close() {
        stop();
        try { listener.destroy(); } catch (Exception ignored) { }
        workers.shutdownNow(); subscription.shutdownNow();
    }
}
