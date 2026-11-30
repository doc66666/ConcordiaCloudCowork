package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.mapper.LoginSessionMapper;
import com.concordia.cloudcowork.core.identity.model.entity.LoginSession;
import com.concordia.cloudcowork.core.identity.model.value.LoginSessionKeys;
import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class LoginSessionServiceTest {
    final String sid = "11111111-1111-4111-8111-111111111111";
    LoginSessionMapper mapper = mock(LoginSessionMapper.class);
    PermissionOutboxMapper outbox = mock(PermissionOutboxMapper.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") ValueOperations<String,String> values = mock(ValueOperations.class);
    Instant now = Instant.parse("2026-11-30T00:00:00Z");
    LoginSessionService service = new LoginSessionService(mapper, outbox, redis, Clock.fixed(now, ZoneOffset.UTC));
    LoginSession family() { var f = new LoginSession(); f.setId(sid); f.setUserId(7L); f.setExpiresAt(now.plusSeconds(600)); return f; }
    @BeforeEach void setup() { when(redis.opsForValue()).thenReturn(values); }
    @AfterEach void cleanup() { if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization(); }
    @Test void cachedSessionIsBoundToOwnerWithoutDatabaseRead() {
        when(values.get(LoginSessionKeys.state(sid))).thenReturn("ACTIVE:7");
        assertTrue(service.isActive(sid, 7)); assertFalse(service.isActive(sid, 8)); verifyNoInteractions(mapper);
    }
    @Test void cacheMissCannotOverwriteAConcurrentRevocation() {
        when(values.get(LoginSessionKeys.state(sid))).thenReturn(null, "REVOKED");
        when(mapper.find(sid)).thenReturn(family());
        assertFalse(service.isActive(sid, 7));
        verify(values).setIfAbsent(LoginSessionKeys.state(sid), "ACTIVE:7", Duration.ofSeconds(30));
        verify(values, never()).set(anyString(), eq("ACTIVE:7"), any(Duration.class));
    }
    @Test void revocationWritesOutboxBeforeCommitAndOnlyPublishesCacheAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        when(mapper.revoke(sid, now)).thenReturn(1); when(outbox.insert(any())).thenReturn(1);
        service.revoke(family());
        var event = org.mockito.ArgumentCaptor.forClass(PermissionOutboxEvent.class); verify(outbox).insert(event.capture());
        assertEquals(PermissionEventType.LOGIN_SESSION_REVOKED, event.getValue().getEventType());
        assertEquals(sid, event.getValue().getSessionId()); assertNull(event.getValue().getWorkspaceId());
        verifyNoInteractions(values);
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
        verify(values).set(LoginSessionKeys.state(sid), "REVOKED", Duration.ofDays(31));
    }
    @Test void missingSidAndUnavailableCacheNeverAuthorize() {
        assertFalse(service.isActive(null, 7)); assertFalse(service.isActive("malformed", 7));
        when(values.get(anyString())).thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("offline"));
        assertThrows(com.concordia.cloudcowork.core.identity.exception.SessionStateUnavailableException.class, () -> service.isActive(sid, 7));
    }
}
