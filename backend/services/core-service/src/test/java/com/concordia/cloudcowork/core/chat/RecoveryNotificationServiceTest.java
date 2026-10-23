package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryNotificationServiceTest {
    @Test void derivesWorkspaceAndStablePayloadAndDoesNotPretendConflictWasAccepted() {
        var mapper=mock(ChatDeliveryMapper.class); var documents=mock(DocumentMapper.class);
        var json=JsonMapper.builder().build(); var service=new ChatDeliveryServiceImpl(mapper,json,documents);
        var dto=new RecoveryNotificationDto(); dto.setRecoveryId(UUID.randomUUID()); dto.setStatus("FAILED");
        var node=new DocumentNode(); node.setWorkspaceId(7L); node.setType(DocumentNodeType.DOCUMENT);
        when(documents.findByNodeId(10L)).thenReturn(Optional.of(node));
        when(mapper.insertIdempotent(eq(dto.getRecoveryId()),anyString())).thenAnswer(call -> {
            var payload=json.readTree((String)call.getArgument(1));
            assertEquals("7",payload.path("workspaceId").asText());
            assertEquals(dto.getRecoveryId().toString(),payload.path("eventId").asText());
            assertFalse(payload.has("senderId")); return 1;
        });
        service.recoveryCompleted(10L,dto);
        when(mapper.insertIdempotent(any(),anyString())).thenReturn(0);
        assertThrows(IllegalStateException.class,()->service.recoveryCompleted(10L,dto));
        when(documents.findByNodeId(11L)).thenReturn(Optional.empty());
        service.recoveryCompleted(11L,dto); // Deleted document: nothing to notify.
        verify(mapper,times(2)).insertIdempotent(any(),anyString());
    }
}
