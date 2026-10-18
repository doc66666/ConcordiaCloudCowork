package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.mq.PermissionEventListener;
import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType;
import com.concordia.cloudcowork.collaborationservice.service.PermissionInvalidationService;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.message.MessageId;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PermissionEventListenerTest {
    final JsonMapper json = JsonMapper.builder().build();
    final PermissionInvalidationService service = mock(PermissionInvalidationService.class);

    @Test void deletionRequiresDocumentIdAndRejectsMixedMemberDimensions() {
        var listener = new PermissionEventListener(json, service, 100);
        var event = event(); event.setEventType(PermissionEventType.DOCUMENT_DELETED);
        event.setDocumentId(10L);
        assertEquals(ConsumeResult.FAILURE, listener.consume(message(event)));
        event.setUserId(null); event.setWorkspacePermissionVersion(null); event.setDocumentId(null);
        assertEquals(ConsumeResult.FAILURE, listener.consume(message(event)));
        verifyNoInteractions(service);
        event.setDocumentId(10L);
        when(service.invalidate(any())).thenReturn(CompletableFuture.completedFuture(null));
        assertEquals(ConsumeResult.SUCCESS, listener.consume(message(event)));
        verify(service).invalidate(any());
    }

    @Test void waitsForAllActionsBeforeAcknowledging() throws Exception {
        var completion = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        when(service.invalidate(any())).thenAnswer(call -> { entered.countDown(); return completion; });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var result = pool.submit(() -> new PermissionEventListener(json, service, 2000).consume(message(event())));
            assertTrue(entered.await(1, TimeUnit.SECONDS)); assertFalse(result.isDone());
            completion.complete(null);
            assertEquals(ConsumeResult.SUCCESS, result.get(2, TimeUnit.SECONDS));
        }
    }

    @Test void failureAndTimeoutAreNotAcknowledgedAndTimeoutDoesNotCancelActions() {
        var completion = new CompletableFuture<Void>();
        when(service.invalidate(any())).thenReturn(completion);
        assertEquals(ConsumeResult.FAILURE, new PermissionEventListener(json, service, 20).consume(message(event())));
        assertFalse(completion.isDone());
        completion.completeExceptionally(new IllegalStateException("EventLoop failed"));
        assertEquals(ConsumeResult.FAILURE, new PermissionEventListener(json, service, 20).consume(message(event())));
    }

    @Test void interruptedWaitRestoresFlag() throws Exception {
        when(service.invalidate(any())).thenReturn(new CompletableFuture<>());
        var result = new AtomicReference<ConsumeResult>(); var restored = new AtomicReference<Boolean>();
        var entered = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            entered.countDown();
            result.set(new PermissionEventListener(json, service, 5000).consume(message(event())));
            restored.set(Thread.currentThread().isInterrupted());
        });
        thread.start(); assertTrue(entered.await(1, TimeUnit.SECONDS)); thread.interrupt(); thread.join(2000);
        assertFalse(thread.isAlive()); assertEquals(ConsumeResult.FAILURE, result.get()); assertTrue(restored.get());
    }

    @Test void malformedNullInvalidIdsAndMismatchedMetadataNeverReachBusinessHandler() {
        var listener = new PermissionEventListener(json, service, 20);
        for (String body : List.of("not-json", "null", "{}")) {
            assertEquals(ConsumeResult.FAILURE, listener.consume(raw(body, "WORKSPACE_MEMBER_REMOVED", "x")));
        }
        var event = event(); event.setWorkspaceId(0L);
        assertEquals(ConsumeResult.FAILURE, listener.consume(message(event)));
        event = event();
        assertEquals(ConsumeResult.FAILURE, listener.consume(raw(json.writeValueAsString(event), "WORKSPACE_MEMBER_REMOVED", "wrong-key")));
        assertEquals(ConsumeResult.FAILURE, listener.consume(raw(json.writeValueAsString(event), "WORKSPACE_MEMBER_ROLE_CHANGED", event.getEventId().toString())));
        verifyNoInteractions(service);
    }

    @Test void noLocalConnectionsCanBeSuccessfullyHandled() {
        when(service.invalidate(any())).thenReturn(CompletableFuture.completedFuture(null));
        assertEquals(ConsumeResult.SUCCESS, new PermissionEventListener(json, service, 100).consume(message(event())));
    }

    MessageView message(PermissionChangedEventDto event) {
        return raw(json.writeValueAsString(event), event.getEventType().name(), event.getEventId().toString());
    }
    MessageView raw(String body, String tag, String key) {
        var message = mock(MessageView.class);
        when(message.getBody()).thenReturn(ByteBuffer.wrap(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(message.getTag()).thenReturn(Optional.of(tag)); when(message.getKeys()).thenReturn(List.of(key));
        when(message.getMessageId()).thenReturn(mock(MessageId.class));
        return message;
    }
    static PermissionChangedEventDto event() {
        var event = new PermissionChangedEventDto(); event.setEventId(UUID.randomUUID());
        event.setEventType(PermissionEventType.WORKSPACE_MEMBER_REMOVED); event.setWorkspaceId(7L);
        event.setUserId(8L); event.setWorkspacePermissionVersion(21L); event.setCreatedAt(Instant.now());
        return event;
    }
}
