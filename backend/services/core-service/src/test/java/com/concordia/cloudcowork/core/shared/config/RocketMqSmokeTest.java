package com.concordia.cloudcowork.core.shared.config;

import com.concordia.cloudcowork.core.shared.mq.PermissionOutboxPublisher;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.OutboxStatus;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** 只收发独立学习 Topic；不查询 Outbox、不通知 collaboration，不修改权限。 */
@EnabledIfEnvironmentVariable(named = "ROCKETMQ_SMOKE_ENDPOINTS", matches = ".+")
class RocketMqSmokeTest {
    @Test
    @Timeout(90)
    void publisherSendsBusinessJsonWithTagAndKeyToLearningTopic() throws Exception {
        String topic = "ccw-mq-learning";
        var event = new PermissionOutboxEvent();
        event.setEventId(UUID.randomUUID());
        event.setEventType(PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED);
        event.setWorkspaceId(42L);
        event.setUserId(8L);
        event.setWorkspacePermissionVersion(19L);
        event.setCreatedAt(Instant.parse("2026-10-06T07:00:00Z"));
        event.setClaimToken(UUID.randomUUID());
        event.setAttempts(2);
        event.setStatus(OutboxStatus.PROCESSING);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("publisher-smoke", Map.of(
                    "app.rocketmq.enabled", "true",
                    "app.rocketmq.endpoints", System.getenv("ROCKETMQ_SMOKE_ENDPOINTS"),
                    "app.rocketmq.topic", topic,
                    "app.rocketmq.tls-enabled", "false")));
            context.registerBean(ObjectMapper.class, () -> JsonMapper.builder().build());
            context.register(RocketMqConfig.class, PermissionOutboxPublisher.class);
            context.refresh();
            var provider = context.getBean(ClientServiceProvider.class);
            try (var consumer = provider.newSimpleConsumerBuilder()
                    .setClientConfiguration(context.getBean(ClientConfiguration.class))
                    .setConsumerGroup("ccw-mq-learning-consumer")
                    .setAwaitDuration(Duration.ofSeconds(5))
                    .setSubscriptionExpressions(Map.of(topic,
                            new FilterExpression(event.getEventType().name(), FilterExpressionType.TAG)))
                    .build()) {
                String sentId = context.getBean(PermissionOutboxPublisher.class).publishPermissionOutbox(event);
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                boolean received = false;
                while (!received && System.nanoTime() < deadline) {
                    for (var message : consumer.receive(8, Duration.ofSeconds(30))) {
                        if (message.getKeys().contains(event.getEventId().toString())) {
                            assertEquals(sentId, message.getMessageId().toString());
                            assertEquals(event.getEventType().name(), message.getTag().orElseThrow());
                            String body = StandardCharsets.UTF_8.decode(message.getBody()).toString();
                            var json = context.getBean(ObjectMapper.class).readTree(body);
                            assertEquals(6, json.size());
                            assertEquals(event.getEventId().toString(), json.get("eventId").asText());
                            assertEquals(42L, json.get("workspaceId").asLong());
                            assertEquals(8L, json.get("userId").asLong());
                            assertEquals(19L, json.get("workspacePermissionVersion").asLong());
                            assertEquals(event.getEventType().name(), json.get("eventType").asText());
                            assertEquals(event.getCreatedAt().toString(), json.get("createdAt").asText());
                            System.out.println("MQ PUBLISHER_CONFIRMED messageId=" + sentId + " body=" + body);
                            received = true;
                        }
                        consumer.ack(message);
                    }
                }
                assertTrue(received, "Publisher event was not received within 30 seconds");
            }
        }
    }

    @Test
    @Timeout(90)
    void sendsReceivesAndAcknowledgesOneLearningMessage() throws Exception {
        String topic = "ccw-mq-learning";
        String key = UUID.randomUUID().toString();
        String tag = "learning_" + key.replace("-", "");
        String body = "Hello RocketMQ from ConcordiaCloudCowork";
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("mq-smoke", Map.of(
                    "app.rocketmq.enabled", "true",
                    "app.rocketmq.endpoints", System.getenv("ROCKETMQ_SMOKE_ENDPOINTS"),
                    "app.rocketmq.topic", topic,
                    "app.rocketmq.tls-enabled", "false")));
            context.register(RocketMqConfig.class);
            context.refresh();
            var provider = context.getBean(ClientServiceProvider.class);
            var producer = context.getBean(Producer.class);
            var configuration = context.getBean(ClientConfiguration.class);
            // 先建立订阅，使用本次测试独有的 Tag，避免把旧测试消息当作成功。
            try (var consumer = provider.newSimpleConsumerBuilder()
                    .setClientConfiguration(configuration)
                    .setConsumerGroup("ccw-mq-learning-consumer")
                    .setAwaitDuration(Duration.ofSeconds(5))
                    .setSubscriptionExpressions(Map.of(topic, new FilterExpression(tag, FilterExpressionType.TAG)))
                    .build()) {
                var message = provider.newMessageBuilder()
                        .setTopic(topic).setTag(tag).setKeys(key)
                        .setBody(body.getBytes(StandardCharsets.UTF_8)).build();
                var receipt = producer.send(message);
                assertNotNull(receipt.getMessageId());
                System.out.println("MQ SEND_CONFIRMED messageId=" + receipt.getMessageId());
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                boolean received = false;
                while (!received && System.nanoTime() < deadline) {
                    for (var incoming : consumer.receive(8, Duration.ofSeconds(30))) {
                        assertTrue(incoming.getKeys().contains(key));
                        assertEquals(body, StandardCharsets.UTF_8.decode(incoming.getBody()).toString());
                        assertEquals(receipt.getMessageId(), incoming.getMessageId());
                        System.out.println("MQ RECEIVED body=" + body);
                        consumer.ack(incoming);
                        System.out.println("MQ ACK_CONFIRMED messageId=" + incoming.getMessageId());
                        received = true;
                    }
                }
                assertTrue(received, "No matching learning message received within 30 seconds");
            }
        }
    }
}
