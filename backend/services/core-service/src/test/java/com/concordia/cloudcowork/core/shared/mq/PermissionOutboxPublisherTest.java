package com.concordia.cloudcowork.core.shared.mq;

import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.OutboxStatus;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageId;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PermissionOutboxPublisherTest {
    @Test void deletionPayloadContainsDocumentNotMemberDimensions() throws Exception {
        var producer = mock(Producer.class);
        var receipt = mock(SendReceipt.class);
        when(receipt.getMessageId()).thenReturn(mock(MessageId.class));
        when(producer.send(any())).thenReturn(receipt);
        var json = JsonMapper.builder().build();
        var publisher = new PermissionOutboxPublisher(ClientServiceProvider.loadService(), producer, json, "permission-events", mock(com.concordia.cloudcowork.core.identity.service.LoginSessionService.class));
        var event = event();
        event.setEventType(PermissionEventType.DOCUMENT_DELETED);
        event.setDocumentId(123L); event.setUserId(null); event.setWorkspacePermissionVersion(null);
        publisher.publishPermissionOutbox(event);
        var capture = ArgumentCaptor.forClass(Message.class);
        verify(producer).send(capture.capture());
        var message = capture.getValue();
        assertEquals("DOCUMENT_DELETED", message.getTag().orElseThrow());
        var payload = json.readTree(StandardCharsets.UTF_8.decode(message.getBody().duplicate()).toString());
        assertEquals(5, payload.size()); assertEquals(123, payload.get("documentId").asLong());
        assertFalse(payload.has("userId")); assertFalse(payload.has("workspacePermissionVersion"));
        assertEquals(event.getEventId().toString(), payload.get("eventId").asText());
    }

    @Test void buildsBusinessPayloadAndReturnsReceiptUsingInjectedTopic() throws Exception {
        var provider = ClientServiceProvider.loadService();
        var producer = mock(Producer.class);
        var receipt = mock(SendReceipt.class);
        var messageId = mock(MessageId.class);
        when(messageId.toString()).thenReturn("mq-test-receipt");
        when(receipt.getMessageId()).thenReturn(messageId);
        when(producer.send(any())).thenReturn(receipt);
        var json = JsonMapper.builder().build();
        // Spring 创建 Publisher，验证 topic 确实取自构造器配置。
        new ApplicationContextRunner().withUserConfiguration(PermissionOutboxPublisher.class)
                .withPropertyValues("app.rocketmq.enabled=true", "app.rocketmq.topic=ccw-mq-learning")
                .withBean(ClientServiceProvider.class, () -> provider)
                .withBean(Producer.class, () -> producer)
                .withBean(ObjectMapper.class, () -> json)
                .withBean(com.concordia.cloudcowork.core.identity.service.LoginSessionService.class, () -> mock(com.concordia.cloudcowork.core.identity.service.LoginSessionService.class))
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var event = event();
                    assertEquals("mq-test-receipt", context.getBean(PermissionOutboxPublisher.class)
                            .publishPermissionOutbox(event));
                    var capture = ArgumentCaptor.forClass(Message.class);
                    verify(producer).send(capture.capture());
                    var message = capture.getValue();
                    assertEquals("ccw-mq-learning", message.getTopic());
                    assertEquals(event.getEventType().name(), message.getTag().orElseThrow());
                    assertEquals(Set.of(event.getEventId().toString()), Set.copyOf(message.getKeys()));
                    var payload = json.readTree(StandardCharsets.UTF_8.decode(message.getBody().duplicate()).toString());
                    assertEquals(6, payload.size());
                    assertEquals(event.getEventId().toString(), payload.get("eventId").asText());
                    assertEquals(event.getEventType().name(), payload.get("eventType").asText());
                    assertEquals(42, payload.get("workspaceId").asLong());
                    assertEquals(8, payload.get("userId").asLong());
                    assertEquals(19, payload.get("workspacePermissionVersion").asLong());
                    assertEquals(event.getCreatedAt().toString(), payload.get("createdAt").asText());
                    for (String field : new String[]{"claimToken", "lockedUntil", "attempts", "status", "publishedAt", "nextAttemptAt"}) {
                        assertFalse(payload.has(field), "Leaked delivery field: " + field);
                    }
                });
    }

    @Test void failedSendKeepsOriginalClientExceptionAndDoesNotRetryInPublisher() throws Exception {
        var producer = mock(Producer.class);
        var failure = new ClientException("Broker unavailable");
        when(producer.send(any())).thenThrow(failure);
        var publisher = new PermissionOutboxPublisher(ClientServiceProvider.loadService(), producer,
                JsonMapper.builder().build(), "ccw-mq-learning", mock(com.concordia.cloudcowork.core.identity.service.LoginSessionService.class));
        var thrown = assertThrows(RuntimeException.class, () -> publisher.publishPermissionOutbox(event()));
        assertEquals("Permission event publication failed", thrown.getMessage());
        assertSame(failure, thrown.getCause());
        verify(producer, times(1)).send(any());
    }

    @Test void disabledPublisherDoesNotRequireMqBeans() {
        new ApplicationContextRunner().withUserConfiguration(PermissionOutboxPublisher.class).run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(PermissionOutboxPublisher.class).isEmpty());
        });
    }

    static PermissionOutboxEvent event() {
        var event = new PermissionOutboxEvent();
        event.setEventId(UUID.randomUUID());
        event.setEventType(PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED);
        event.setWorkspaceId(42L);
        event.setUserId(8L);
        event.setWorkspacePermissionVersion(19L);
        event.setCreatedAt(Instant.parse("2026-10-06T07:00:00Z"));
        event.setStatus(OutboxStatus.PROCESSING);
        event.setAttempts(3);
        event.setClaimToken(UUID.randomUUID());
        event.setLockedUntil(Instant.parse("2026-10-06T07:00:30Z"));
        event.setNextAttemptAt(event.getCreatedAt());
        return event;
    }
}
