package com.concordia.cloudcowork.core.document;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.CreateWsTicketDto;
import com.concordia.cloudcowork.core.document.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.impl.WsTicketServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WsTicketServiceTest {
    private final DocumentMapper mapper = mock(DocumentMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final Instant now = Instant.parse("2026-10-04T08:00:00Z");
    private WsTicketServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new WsTicketServiceImpl(references(null, null, null, mapper), redis, json, Clock.fixed(now, ZoneOffset.UTC),
                30, "ws://127.0.0.1:8082/realtime");
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(mapper.findReadableTicketData(8L, 10L)).thenAnswer(ignored -> Optional.of(data()));
    }

    static CreateWsTicketDto request() {
        var request = new CreateWsTicketDto();
        request.setDeviceId("4CA1F0C4-32B7-4C32-9E9F-9B50745DB873");
        request.setClientInstanceId("36fa3dc2-dc84-4cab-a9a2-0cf3440c167f");
        return request;
    }

    static WsTicketDataDto data() {
        var data = new WsTicketDataDto();
        data.setUserId(8L);
        data.setWorkspaceId(7L);
        data.setDocumentId(10L);
        data.setNodeType(DocumentNodeType.DOCUMENT);
        data.setRole("VIEWER");
        data.setPermissionVersion(9L);
        return data;
    }

    @Test
    void issuesRandomTicketWithAtomicTtlAndServerDerivedViewerPermission() {
        var result = service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111");
        String ticket = result.getWebSocketUrl().split("ticket=")[1];
        assertTrue(ticket.matches("[A-Za-z0-9_-]{43}"));
        assertEquals(32, java.util.Base64.getUrlDecoder().decode(ticket).length);
        assertEquals(30, result.getExpiresInSeconds());
        assertEquals(now.plusSeconds(30), result.getExpiresAt());
        var key = ArgumentCaptor.forClass(String.class);
        var payload = ArgumentCaptor.forClass(String.class);
        verify(values).setIfAbsent(key.capture(), payload.capture(), eq(Duration.ofSeconds(30)));
        assertEquals(WsTicketServiceImpl.redisKey(ticket), key.getValue());
        assertFalse(key.getValue().contains(ticket));
        assertFalse(payload.getValue().contains(ticket));
        assertEquals("2026-10-04T08:00:30Z", json.readTree(payload.getValue()).get("expiresAt").asString());
        var stored = json.readValue(payload.getValue(), WsTicketDataDto.class);
        assertEquals(1, stored.getSchemaVersion());
        assertEquals(8L, stored.getUserId());
        assertEquals(7L, stored.getWorkspaceId());
        assertEquals(10L, stored.getDocumentId());
        assertEquals("VIEWER", stored.getRole());
        assertEquals(9L, stored.getPermissionVersion());
        assertEquals(request().getDeviceId().toLowerCase(java.util.Locale.ROOT), stored.getDeviceId());
        assertEquals(now, stored.getIssuedAt());
        assertEquals(result.getExpiresAt(), stored.getExpiresAt());
    }

    @Test
    void repeatedRequestsIssueDifferentTicketsWithoutOverwriting() {
        String first = service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111").getWebSocketUrl();
        String second = service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111").getWebSocketUrl();
        assertNotEquals(first, second);
        verify(values, times(2)).setIfAbsent(anyString(), anyString(), eq(Duration.ofSeconds(30)));
    }

    @Test void routesAfterAuthorizationAndBeforeTicketCreationWithoutChangingIdentity() {
        var routes=mock(com.concordia.cloudcowork.core.document.service.RealtimeRouteService.class);
        service.setRoutes(routes);
        var request=request();request.setFailedEndpoints(java.util.List.of("wss://a.example/realtime"));
        when(routes.selectEndpoint(10,request.getFailedEndpoints())).thenReturn("wss://b.example/realtime");
        assertTrue(service.issueTicket(8L,10L,request, "11111111-1111-4111-8111-111111111111").getWebSocketUrl().startsWith("wss://b.example/realtime?ticket="));
        clearInvocations(redis,values,routes);
        when(routes.selectEndpoint(10,request.getFailedEndpoints())).thenThrow(new WsTicketUnavailableException());
        assertThrows(WsTicketUnavailableException.class,()->service.issueTicket(8L,10L,request, "11111111-1111-4111-8111-111111111111"));
        verifyNoInteractions(redis,values);
        clearInvocations(routes);
        when(mapper.findReadableTicketData(8L,10L)).thenReturn(Optional.empty());
        assertThrows(DocumentNotFoundException.class,()->service.issueTicket(8L,10L,request, "11111111-1111-4111-8111-111111111111"));
        verifyNoInteractions(routes);
    }

    @Test
    void invisibleAndMissingDocumentsDoNotTouchRedis() {
        when(mapper.findReadableTicketData(8L, 10L)).thenReturn(Optional.empty());
        assertThrows(DocumentNotFoundException.class, () -> service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111"));
        verifyNoInteractions(redis, values);
    }

    @Test
    void foldersCannotReceiveTickets() {
        var folder = data();
        folder.setNodeType(DocumentNodeType.FOLDER);
        when(mapper.findReadableTicketData(8L, 10L)).thenReturn(Optional.of(folder));
        assertThrows(InvalidDocumentRequestException.class, () -> service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111"));
        verifyNoInteractions(redis, values);
    }

    @Test
    void malformedInputsFailBeforeQueryOrRedis() {
        var invalid = request();
        invalid.setDeviceId("not-a-uuid");
        assertThrows(InvalidDocumentRequestException.class, () -> service.issueTicket(8L, 10L, invalid, "11111111-1111-4111-8111-111111111111"));
        assertThrows(InvalidDocumentRequestException.class, () -> service.issueTicket(8L, -1L, request(), "11111111-1111-4111-8111-111111111111"));
        assertThrows(InvalidDocumentRequestException.class, () -> service.issueTicket(8L, 10L, null, "11111111-1111-4111-8111-111111111111"));
        verifyNoInteractions(mapper, redis, values);
    }

    @Test
    void redisFailureAndUnknownResultsFailClosedWithoutLeakingDetails() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("sensitive backend details"));
        var error = assertThrows(WsTicketUnavailableException.class,
                () -> service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111"));
        assertFalse(error.getMessage().contains("sensitive"));
        assertNull(error.getCause());
        doReturn(null).when(values).setIfAbsent(anyString(), anyString(), any(Duration.class));
        assertThrows(WsTicketUnavailableException.class, () -> service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111"));
    }

    @Test
    void keyCollisionsRetryWithNewKeyAndStopAfterThreeAttempts() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false, true);
        service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111");
        var keys = ArgumentCaptor.forClass(String.class);
        verify(values, times(2)).setIfAbsent(keys.capture(), anyString(), any(Duration.class));
        assertNotEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
        clearInvocations(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        assertThrows(WsTicketUnavailableException.class, () -> service.issueTicket(8L, 10L, request(), "11111111-1111-4111-8111-111111111111"));
        verify(values, times(3)).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void rejectsLongLivedTicketsAndUnsafePublicUrls() {
        assertThrows(IllegalArgumentException.class, () -> new WsTicketServiceImpl(references(null, null, null, mapper), redis,
                json, Clock.systemUTC(), 86400, "ws://127.0.0.1:8082/realtime"));
        for (String url : new String[]{"http://localhost/realtime", "ws://example.com/realtime",
                "wss://user:secret@example.com/realtime", "wss://example.com/realtime?ticket=foo",
                "wss://example.com/realtime#foo"}) {
            assertThrows(IllegalArgumentException.class, () -> new WsTicketServiceImpl(
                    references(null, null, null, mapper), redis, json, Clock.systemUTC(), 30, url));
        }
    }
}
