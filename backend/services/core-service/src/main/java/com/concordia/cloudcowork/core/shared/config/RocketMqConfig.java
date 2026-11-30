package com.concordia.cloudcowork.core.shared.config;

import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/** 只建立可复用的 SDK 客户端；没有定时扫描，也不会在启动时发送业务事件。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.rocketmq", name = "enabled", havingValue = "true")
public class RocketMqConfig {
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

    @Bean(destroyMethod = "close")
    public Producer permissionEventProducer(ClientServiceProvider provider,
            ClientConfiguration configuration,
            @Value("${app.rocketmq.topic:permission-events}") String topic) throws ClientException {
        // build 时获取 Topic 路由，因此需要先启动 MQ 并创建 Topic。
        return provider.newProducerBuilder()
                .setClientConfiguration(configuration)
                .setTopics(topic)
                .setMaxAttempts(3)
                .build();
    }
}
