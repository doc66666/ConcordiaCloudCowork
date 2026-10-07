package com.concordia.cloudcowork.collaborationservice.config;

import com.concordia.cloudcowork.collaborationservice.mq.PermissionEventListener;
import com.concordia.cloudcowork.collaborationservice.service.PermissionInvalidationService;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Map;

/** 每个固定 collaboration 实例使用独立、稳定的消费组。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.rocketmq", name = "enabled", havingValue = "true")
public class RocketMqConsumerConfig {
    @Bean
    public ClientServiceProvider rocketMqProvider() {
        return ClientServiceProvider.loadService();
    }

    @Bean
    public ClientConfiguration rocketMqClientConfiguration(
            @Value("${app.rocketmq.endpoints}") String endpoints,
            @Value("${app.rocketmq.tls-enabled:true}") boolean tlsEnabled) {
        return ClientConfiguration.newBuilder()
                .setEndpoints(endpoints)
                .enableSsl(tlsEnabled)
                .setRequestTimeout(Duration.ofSeconds(3))
                .build();
    }

    @Bean
    public PermissionEventListener permissionEventListener(ObjectMapper objectMapper,
            PermissionInvalidationService invalidations,
            @Value("${app.rocketmq.invalidation-timeout-ms:3000}") long invalidationTimeoutMs) {
        return new PermissionEventListener(objectMapper, invalidations, invalidationTimeoutMs);
    }

    @Bean(destroyMethod = "close")
    public PushConsumer permissionEventConsumer(ClientServiceProvider provider,
            ClientConfiguration configuration, PermissionEventListener listener,
            @Value("${app.rocketmq.topic:ccw-mq-learning}") String topic,
            @Value("${app.rocketmq.consumer-group}") String group,
            @Value("${app.rocketmq.consumer-thread-count:2}") int threadCount) throws ClientException {
        if (threadCount <= 0) {
            throw new IllegalArgumentException("consumer-thread-count must be greater than 0");
        }
        // 学习 Topic 还有普通文本实验，只订阅 Publisher 发出的两类业务 JSON 标签。
        var filter = new FilterExpression(
                "WORKSPACE_MEMBER_REMOVED || WORKSPACE_MEMBER_ROLE_CHANGED", FilterExpressionType.TAG);
        return provider.newPushConsumerBuilder()
                .setClientConfiguration(configuration)
                .setConsumerGroup(group)
                .setSubscriptionExpressions(Map.of(topic, filter))
                .setConsumptionThreadCount(threadCount)
                .setMaxCacheMessageCount(32)
                .setMaxCacheMessageSizeInBytes(128 * 1024)
                .setMessageListener(listener)
                .build();
    }
}
