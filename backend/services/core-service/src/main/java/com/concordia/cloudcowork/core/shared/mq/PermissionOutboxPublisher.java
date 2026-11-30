package com.concordia.cloudcowork.core.shared.mq;

import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.SendReceipt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.Serializable;
import java.util.Map;

@Component
@ConditionalOnProperty(
        prefix = "app.rocketmq",
        name = "enabled",
        havingValue = "true"
)
public class PermissionOutboxPublisher {

    private final ClientServiceProvider provider;
    private final Producer producer;
    private final ObjectMapper objectMapper;
    private final String topic;
    private final com.concordia.cloudcowork.core.identity.service.LoginSessionService loginSessions;
    public  PermissionOutboxPublisher(ClientServiceProvider provider,
                                      Producer producer,
                                      ObjectMapper objectMapper,
                                      @Value("${app.rocketmq.topic:permission-events}") String topic, com.concordia.cloudcowork.core.identity.service.LoginSessionService loginSessions) {
        this.provider = provider;
        this.producer = producer;
        this.objectMapper = objectMapper;
        this.topic = topic; this.loginSessions = loginSessions;
    }

    public String publishPermissionOutbox(PermissionOutboxEvent event) {
        // Retrying this durable event also repairs a failed afterCommit cache update.
        if (event.getEventType() == PermissionEventType.LOGIN_SESSION_REVOKED) loginSessions.publishRevoked(event.getSessionId());
        Map<String, Serializable> payload = new java.util.LinkedHashMap<>();
        payload.put("eventId", event.getEventId()); payload.put("eventType", event.getEventType());
        payload.put("createdAt", event.getCreatedAt());
        if (event.getWorkspaceId() != null) payload.put("workspaceId", event.getWorkspaceId());
        if (event.getDocumentId() != null) payload.put("documentId", event.getDocumentId());
        if (event.getUserId() != null) payload.put("userId", event.getUserId());
        if (event.getWorkspacePermissionVersion() != null) payload.put("workspacePermissionVersion", event.getWorkspacePermissionVersion());
        if (event.getSessionId() != null) payload.put("sessionId", event.getSessionId());
        Message message = provider.newMessageBuilder()
                .setTopic(topic)
                .setTag(event.getEventType().name())
                .setKeys(event.getEventId().toString())
                .setBody(objectMapper.writeValueAsBytes(payload))
                .build();
        try {
            SendReceipt sendReceipt = producer.send(message);
            return sendReceipt.getMessageId().toString();
        } catch (ClientException e) {
            throw new RuntimeException("Permission event publication failed", e);
        }

    }
}
