package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.service.impl.WsTicketServiceImpl;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.collaborationservice.exception.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.RedisConnectionFailureException;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.Base64;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class WsTicketServiceTest {
    static final String TICKET = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    final ValueOperations<String, String> values = mock(ValueOperations.class);
    final JsonMapper json = JsonMapper.builder().build();
    final WsTicketServiceImpl service = new WsTicketServiceImpl(redis, json);

    WsTicketServiceTest() { when(redis.opsForValue()).thenReturn(values); }

    static WsTicketDataDto data() {
        var d = new WsTicketDataDto();
        d.setSchemaVersion(1); d.setUserId(8L); d.setWorkspaceId(7L); d.setDocumentId(10L);
        d.setNodeType("DOCUMENT"); d.setRole("VIEWER"); d.setPermissionVersion(9L);
        d.setDeviceId("4ca1f0c4-32b7-4c32-9e9f-9b50745db873");
        d.setSessionId("11111111-1111-4111-8111-111111111111"); d.setClientInstanceId("36fa3dc2-dc84-4cab-a9a2-0cf3440c167f");
        d.setIssuedAt(Instant.now()); d.setExpiresAt(d.getIssuedAt().plusSeconds(30));
        return d;
    }

    @Test void consumesAtomicPayloadAndRetainsServerIdentity() {
        when(values.getAndDelete(WsTicketServiceImpl.redisKey(TICKET))).thenReturn(json.writeValueAsString(data()));
        var result = service.consume(TICKET);
        assertEquals(8L, result.getUserId()); assertEquals(10L, result.getDocumentId());
        assertEquals("VIEWER", result.getRole());
        verify(values).getAndDelete(WsTicketServiceImpl.redisKey(TICKET));
        verifyNoMoreInteractions(values);
    }

    @Test void rejectsMalformedTicketsBeforeRedis() {
        for (String ticket : new String[]{"", "fake", "A".repeat(42) + "B", "A".repeat(44)})
            assertThrows(InvalidWsTicketException.class, () -> service.consume(ticket));
        assertThrows(InvalidWsTicketException.class, () -> service.consume(null));
        verifyNoInteractions(redis);
    }

    @Test void missingPayloadAndCorruptJsonFailClosed() {
        assertThrows(InvalidWsTicketException.class, () -> service.consume(TICKET));
        when(values.getAndDelete(anyString())).thenReturn("{broken", "null", "{}");
        for (int i = 0; i < 3; i++) assertThrows(InvalidWsTicketException.class, () -> service.consume(TICKET));
    }

    @Test void rejectsExpiredUnknownSchemaAndInconsistentPermissionData() {
        for (int i = 0; i < 6; i++) {
            var d = data();
            switch (i) {
                case 0 -> { d.setIssuedAt(Instant.now().minusSeconds(60)); d.setExpiresAt(Instant.now().minusSeconds(30)); }
                case 1 -> d.setSchemaVersion(2);
                case 2 -> d.setRole("ROOT");
                case 3 -> d.setNodeType("FOLDER");
                case 4 -> d.setPermissionVersion(null);
                case 5 -> d.setExpiresAt(d.getIssuedAt().plusSeconds(3600));
            }
            when(values.getAndDelete(anyString())).thenReturn(json.writeValueAsString(d));
            assertThrows(InvalidWsTicketException.class, () -> service.consume(TICKET));
        }
    }

    @Test void redisFailureNeverAuthenticatesOrLeaksBackendDetails() {
        when(values.getAndDelete(anyString())).thenThrow(new RedisConnectionFailureException("sensitive"));
        var e = assertThrows(WsTicketUnavailableException.class, () -> service.consume(TICKET));
        assertNull(e.getCause()); assertFalse(e.getMessage().contains("sensitive"));
    }
}
