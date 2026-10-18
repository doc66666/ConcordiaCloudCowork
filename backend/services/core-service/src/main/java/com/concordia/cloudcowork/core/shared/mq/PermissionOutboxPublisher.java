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
    public  PermissionOutboxPublisher(ClientServiceProvider provider,
                                      Producer producer,
                                      ObjectMapper objectMapper,
                                      @Value("${app.rocketmq.topic:permission-events}") String topic) {
        this.provider = provider;
        this.producer = producer;
        this.objectMapper = objectMapper;
        this.topic = topic;
    }

    public String publishPermissionOutbox(PermissionOutboxEvent event) {
        Map<String, Serializable> payload = event.getEventType() == PermissionEventType.DOCUMENT_DELETED
                ? Map.of("eventId",event.getEventId(),"eventType",event.getEventType(),
                    "workspaceId",event.getWorkspaceId(),"documentId",event.getDocumentId(),"createdAt",event.getCreatedAt())
                : Map.of(
                "eventId", event.getEventId(),
                "eventType", event.getEventType(),
                "workspaceId", event.getWorkspaceId(),
                "userId", event.getUserId(),
                "workspacePermissionVersion", event.getWorkspacePermissionVersion(),
                "createdAt", event.getCreatedAt()
        );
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
