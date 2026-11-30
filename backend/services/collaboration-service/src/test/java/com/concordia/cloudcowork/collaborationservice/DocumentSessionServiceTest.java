package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentAccessClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentSessionServiceImpl;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.DefaultChannelId;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentSessionServiceTest {
    final CoreDocumentAccessClient client = mock(CoreDocumentAccessClient.class);
    final DocumentSessionServiceImpl service = new DocumentSessionServiceImpl(client);

    static JoinDocumentDto join() {
        var dto = new JoinDocumentDto();
        dto.setDocumentId("10"); dto.setClientInstanceId(WsTicketServiceTest.data().getClientInstanceId());
        dto.setLastSeenServerSeq("0"); dto.setSchemaVersion(1); return dto;
    }

    @Test void validatesBindingsAndUsesCurrentPermissionInsteadOfTicketRole() {
        var access = new DocumentAccessDto(); access.setDocumentId(10L); access.setWorkspaceId(7L);
        access.setRole("EDITOR"); access.setPermissionVersion(20L);
        when(client.check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111")).thenReturn(access);
        var request = join(); request.setClientInstanceId(request.getClientInstanceId().toUpperCase(Locale.ROOT));
        assertEquals(10L, service.validateJoinBinding(WsTicketServiceTest.data(), request));
        assertSame(access, service.authorizeJoin(WsTicketServiceTest.data(), request));
        assertEquals("VIEWER", WsTicketServiceTest.data().getRole());
        assertEquals("EDITOR", access.getRole());
        verify(client).check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111");
    }

    @Test void rejectsMissingIdentityCrossDocumentAndInvalidClientBeforeRpc() {
        assertCode(RealtimeErrorCode.AUTH_REQUIRED, () -> service.authorizeJoin(null, join()));
        var request = join(); request.setDocumentId("11");
        assertCode(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE, () -> service.authorizeJoin(WsTicketServiceTest.data(), request));
        request.setDocumentId("10"); request.setClientInstanceId(UUID.randomUUID().toString());
        assertCode(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, () -> service.authorizeJoin(WsTicketServiceTest.data(), request));
        verifyNoInteractions(client);
    }

    @Test void rejectsInvalidIdsWatermarksAndSchemaIncludingOverflow() {
        for (String id : Arrays.asList(null, "", "0", "-1", "01", "1.0", "9223372036854775808")) {
            var request = join(); request.setDocumentId(id);
            assertCode(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, () -> service.validateJoinBinding(WsTicketServiceTest.data(), request));
        }
        for (String seq : Arrays.asList(null, "-1", "00", "9223372036854775808")) {
            var request = join(); request.setLastSeenServerSeq(seq);
            assertCode(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, () -> service.validateJoinBinding(WsTicketServiceTest.data(), request));
        }
        var request = join(); request.setSchemaVersion(2);
        assertCode(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, () -> service.validateJoinBinding(WsTicketServiceTest.data(), request));
    }

    @Test void roomContainsConnectionsNotUsersAndLastLeaveEvictsIt() {
        // 默认 EmbeddedChannel 使用同一个测试 ID；这里必须模拟不同真实连接的唯一 ID。
        var first = channel(); var second = channel(); var third = channel();
        try {
            service.join(10, first); service.join(10, first); service.join(10, second);
            assertEquals(2, service.participantCount(10));
            service.join(11, third);
            service.leave(10, first); service.leave(10, first);
            assertEquals(1, service.participantCount(10));
            service.leave(10, second); assertEquals(0, service.participantCount(10));
            service.leave(11, third);
        } finally { first.finishAndReleaseAll(); second.finishAndReleaseAll(); third.finishAndReleaseAll(); }
    }

    @Test void concurrentLastLeaveAndNewJoinDoNotLoseTheNewParticipant() throws Exception {
        // EmbeddedChannel 用于内存集合竞争测试；真实 EventLoop 时序另由网络测试保护。
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 200; i++) {
                var first = channel(); var second = channel();
                try {
                    service.join(10, first);
                    var gate = new CountDownLatch(1);
                    var leave = pool.submit(() -> { await(gate); service.leave(10, first); });
                    var join = pool.submit(() -> { await(gate); service.join(10, second); });
                    gate.countDown(); leave.get(3, TimeUnit.SECONDS); join.get(3, TimeUnit.SECONDS);
                    assertEquals(1, service.participantCount(10));
                    service.leave(10, second);
                    assertTrue(((Map<?, ?>)ReflectionTestUtils.getField(service, "sessions")).isEmpty());
                } finally { first.finishAndReleaseAll(); second.finishAndReleaseAll(); }
            }
        }
    }

    static void assertCode(RealtimeErrorCode code, Runnable action) {
        assertEquals(code, assertThrows(RealtimeRequestException.class, action::run).getCode());
    }
    static EmbeddedChannel channel() { return new EmbeddedChannel(DefaultChannelId.newInstance()); }
    static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
    }
}
