package com.concordia.cloudcowork.collaborationservice.mq;

import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;
import com.concordia.cloudcowork.collaborationservice.service.PermissionInvalidationService;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.MessageListener;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class PermissionEventListener implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(PermissionEventListener.class);
    private final ObjectMapper objectMapper;
    private final PermissionInvalidationService invalidations;
    private final long invalidationTimeoutMs;

    public PermissionEventListener(ObjectMapper objectMapper,
                                   PermissionInvalidationService invalidations, long invalidationTimeoutMs) {
        if (invalidationTimeoutMs <= 0) {
            throw new IllegalArgumentException("invalidationTimeoutMs must be greater than 0");
        }
        this.objectMapper = objectMapper;
        this.invalidations = invalidations;
        this.invalidationTimeoutMs = invalidationTimeoutMs;
    }

    @Override
    public ConsumeResult consume(MessageView message) {
        try {
            if (message.getBody().remaining() > 8192) {
                throw new IllegalArgumentException("Permission event body exceeds 8192 bytes");
            }
            String body = StandardCharsets.UTF_8
                    .decode(message.getBody().duplicate())
                    .toString();
            PermissionChangedEventDto event =
                    objectMapper.readValue(body, PermissionChangedEventDto.class);
            if (event == null) {
                log.error("Permission event body is null, messageId={}",
                        message.getMessageId());
                return ConsumeResult.FAILURE;
            }
            if (event.getEventId() == null
                    || event.getEventType() == null
                    || event.getCreatedAt() == null
                    || !validSubject(event)) {
                log.error("Invalid permission event: " +
                                "eventId={}, type={}, workspaceId={}, userId={}, version={}, documentId={}",
                        event.getEventId(), event.getEventType(),
                        event.getWorkspaceId(), event.getUserId(),
                        event.getWorkspacePermissionVersion(), event.getDocumentId());
                return ConsumeResult.FAILURE;
            }
            if (!message.getTag().filter(event.getEventType().name()::equals).isPresent()
                    || !message.getKeys().contains(event.getEventId().toString())) {
                throw new IllegalArgumentException("Permission event Tag/Key does not match body");
            }
            log.info("Received permission event, eventId={}, type={}, workspaceId={}, userId={}, version={}, documentId={}",
                    event.getEventId(), event.getEventType(),
                    event.getWorkspaceId(), event.getUserId(),
                    event.getWorkspacePermissionVersion(), event.getDocumentId());

            CompletableFuture<Void> completion = invalidations.invalidate(event);

            completion.get(invalidationTimeoutMs, TimeUnit.MILLISECONDS);

            return ConsumeResult.SUCCESS;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            log.warn("Permission event consumption interrupted, messageId={}",
                    message.getMessageId(), e);

            return ConsumeResult.FAILURE;
        } catch (Exception e) {
            log.error("Permission event consumption failed, messageId={}",
                    message.getMessageId(), e);
            return ConsumeResult.FAILURE;
        }
    }
    private static boolean validSubject(PermissionChangedEventDto event) {
        if (event.getEventType() == com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType.LOGIN_SESSION_REVOKED) {
            return event.getSessionId() != null && event.getSessionId().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                    && event.getUserId() != null && event.getUserId() > 0 && event.getWorkspaceId() == null
                    && event.getDocumentId() == null && event.getWorkspacePermissionVersion() == null;
        }
        if (event.getWorkspaceId() == null || event.getWorkspaceId() <= 0 || event.getSessionId() != null) return false;
        if (event.getEventType() == com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType.WORKSPACE_ARCHIVED)
            return event.getUserId() == null && event.getDocumentId() == null && event.getWorkspacePermissionVersion() != null && event.getWorkspacePermissionVersion() > 0;
        if(event.getEventType()==com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType.DOCUMENT_DELETED)
            return event.getDocumentId()!=null && event.getDocumentId()>0
                    && event.getUserId()==null && event.getWorkspacePermissionVersion()==null;
        return event.getDocumentId()==null && event.getUserId()!=null && event.getUserId()>0
                && event.getWorkspacePermissionVersion()!=null && event.getWorkspacePermissionVersion()>0;
    }
}
