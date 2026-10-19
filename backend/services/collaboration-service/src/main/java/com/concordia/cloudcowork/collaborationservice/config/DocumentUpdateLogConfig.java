package com.concordia.cloudcowork.collaborationservice.config;

import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.List;

/** 正文日志使用单独连接；不替换 Boot 提供的票据 StringRedisTemplate。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentUpdateLogConfig {
    private com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics metrics =
            com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.NOOP;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics metrics) {
        this.metrics = metrics;
    }
    @Bean(defaultCandidate = false, destroyMethod = "destroy")
    public LettuceConnectionFactory documentLogRedisConnectionFactory(
            @Value("${app.document-log.redis.host}") String host,
            @Value("${app.document-log.redis.port}") int port,
            @Value("${app.document-log.redis.password}") String password) {
        var connection = new RedisStandaloneConfiguration(host, port);
        connection.setDatabase(0);
        connection.setPassword(password);
        var client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(2))
                .clientOptions(ClientOptions.builder().socketOptions(SocketOptions.builder()
                        .connectTimeout(Duration.ofSeconds(2)).build()).build())
                .build();
        return new LettuceConnectionFactory(connection, client);
    }

    @Bean(defaultCandidate = false)
    public RedisTemplate<String, byte[]> documentLogRedisTemplate(
            @Qualifier("documentLogRedisConnectionFactory") LettuceConnectionFactory factory) {
        var template = new RedisTemplate<String, byte[]>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(RedisSerializer.string());
        template.setValueSerializer(RedisSerializer.byteArray());
        template.setHashKeySerializer(RedisSerializer.string());
        template.setHashValueSerializer(RedisSerializer.byteArray());
        return template;
    }

    @Bean
    public DocumentUpdateLogKeys documentUpdateLogKeys(@Value("${app.document-log.scope}") String scope) {
        return new DocumentUpdateLogKeys(scope);
    }

    @Bean
    @SuppressWarnings("rawtypes")
    public DefaultRedisScript<List> appendDocumentUpdateScript() {
        var script = new DefaultRedisScript<List>();
        script.setLocation(new ClassPathResource("redis/append-document-update.lua"));
        script.setResultType(List.class);
        return script;
    }

    @Bean(defaultCandidate = false, destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor documentPresenceWorkers() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2); executor.setMaxPoolSize(2); executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("presence-worker-");
        executor.setWaitForTasksToCompleteOnShutdown(true); executor.setAwaitTerminationSeconds(5);
        metrics.workers(com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Worker.PRESENCE,
                executor, 32);
        return executor;
    }

    @Bean(defaultCandidate = false, destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor documentUpdateWriteWorkers(
            @Value("${app.document-log.write-worker-count:4}") int workerCount,
            @Value("${app.document-log.write-queue-capacity:64}") int queueCapacity) {
        if (workerCount < 1 || workerCount > 32 || queueCapacity < 1 || queueCapacity > 128)
            throw new IllegalArgumentException("Expected write worker count 1..32 and queue capacity 1..128");
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workerCount); executor.setMaxPoolSize(workerCount);
        executor.setQueueCapacity(queueCapacity); executor.setThreadNamePrefix("document-write-");
        executor.setWaitForTasksToCompleteOnShutdown(true); executor.setAwaitTerminationSeconds(10);
        metrics.workers(com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Worker.WRITE,
                executor, queueCapacity);
        return executor;
    }

    @Bean(defaultCandidate = false, destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor documentUpdateSyncWorkers(
            @Value("${app.document-log.sync-worker-count:4}") int workerCount,
            @Value("${app.document-log.sync-queue-capacity:16}") int queueCapacity) {
        if (workerCount < 1 || workerCount > 32 || queueCapacity < 1 || queueCapacity > 128) {
            throw new IllegalArgumentException("Expected sync worker count 1..32 and queue capacity 1..128");
        }
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workerCount);
        executor.setMaxPoolSize(workerCount);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("document-sync-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        metrics.workers(com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Worker.SYNC,
                executor, queueCapacity);
        // 默认拒绝策略抛错；不能使用 CallerRunsPolicy 将 Redis/编码工作转移到 EventLoop。
        return executor;
    }
}
