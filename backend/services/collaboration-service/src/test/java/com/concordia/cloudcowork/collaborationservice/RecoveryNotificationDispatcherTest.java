package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentFeignClient;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentRecoveryMapper;
import com.concordia.cloudcowork.collaborationservice.service.impl.RecoveryNotificationDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.json.JsonMapper;
import java.util.*;
import static org.mockito.Mockito.*;

class RecoveryNotificationDispatcherTest {
    @Test void onlyExplicitDurableAckClearsPendingAndOneFailureDoesNotBlockNext() {
        var tasks=mock(DocumentRecoveryMapper.class); var core=mock(CoreDocumentFeignClient.class);
        var ids=List.of(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());
        when(tasks.claimNotifications(any())).thenReturn(ids.stream().map(id -> Map.<String,Object>of(
                "document_id",10L,"recovery_id",id,"status","DEGRADED")).toList());
        when(core.recoveryNotification(eq(10L),anyMap(),eq("token")))
                .thenThrow(new IllegalStateException("offline"))
                .thenReturn(ResponseEntity.ok("{\"code\":\"OK\",\"data\":{\"accepted\":false}}"))
                .thenReturn(ResponseEntity.ok("{\"code\":\"FAIL\",\"data\":{\"accepted\":true}}"))
                .thenReturn(ResponseEntity.ok("{\"code\":\"OK\",\"data\":{\"accepted\":true}}"));
        new RecoveryNotificationDispatcher(tasks,core,JsonMapper.builder().build(),"token",1000).dispatch();
        for (int i=0;i<3;i++) {
            verify(tasks).retryNotification(eq(ids.get(i)),any(),anyString());
            verify(tasks,never()).notificationHandedOff(eq(ids.get(i)),any());
        }
        verify(tasks).notificationHandedOff(eq(ids.get(3)),any());
    }
}
