package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeBinaryCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 WebSocket 验证二进制入口；只有 Core 权限响应使用受控 HTTP 夹具。 */
class RealtimeClientUpdateIntegrationTest {
    final RealtimeJoinTest fixture = new RealtimeJoinTest();

    @BeforeEach void start() throws Exception { fixture.start(); }
    @AfterEach void stop() { fixture.stop(); }

    @Test void updateBeforeJoinIsRejectedBeforeParsingOrRpc() throws Exception {
        var connection = fixture.connect();
        send(connection, new byte[0]);
        RealtimeJoinTest.assertError(connection.next(), "JOIN_REQUIRED");
        assertEquals(0, fixture.calls.get()); assertFalse(connection.closed.isDone());
    }

    @ParameterizedTest
    @ValueSource(strings = {"OWNER", "ADMIN", "EDITOR"})
    void currentJoinedRoleOverridesOldViewerTicketButDoesNotPretendDelivery(String role) throws Exception {
        fixture.role.set(role);
        var connection = joined();
        assertEquals("VIEWER", WsTicketServiceTest.data().getRole());
        send(connection, update(10, clientId(), 0, payload()));
        RealtimeJoinTest.assertError(connection.next(), "UNSUPPORTED_MESSAGE_TYPE");
        assertEquals(1, fixture.calls.get()); assertEquals(1, fixture.sessions.participantCount(10));
        connection.command("PING", java.util.Map.of());
        assertEquals("PONG", connection.next().path("type").asText());
        assertFalse(connection.closed.isDone());
    }

    @Test void viewerCannotSubmitEvenMalformedUpdatesAndRemainsConnected() throws Exception {
        fixture.role.set("VIEWER"); var connection = joined();
        send(connection, new byte[0]);
        RealtimeJoinTest.assertError(connection.next(), "READ_ONLY");
        assertEquals(1, fixture.calls.get());
        connection.command("PING", java.util.Map.of());
        assertEquals("PONG", connection.next().path("type").asText());
        assertFalse(connection.closed.isDone());
    }

    @Test void recordedRevocationRejectsUpdateBeforeQueuedConnectionClosure() throws Exception {
        var connection = joined();
        // 只记录水位，不提交撤权任务，验证每次编辑入口确实检查已知权限版本。
        fixture.registry.recordChangeVersion(7, 8, 21);
        send(connection, update(10, clientId(), 0, payload()));
        RealtimeJoinTest.assertError(connection.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, connection.closed.get(5, TimeUnit.SECONDS));
        fixture.waitCount(0); assertEquals(1, fixture.calls.get());
    }

    @Test void messageCannotChangeDocuments() throws Exception {
        var connection = joined();
        send(connection, update(11, clientId(), 0, payload()));
        RealtimeJoinTest.assertError(connection.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, connection.closed.get(5, TimeUnit.SECONDS));
        fixture.waitCount(0); assertEquals(1, fixture.calls.get());
    }

    @Test void messageCannotImpersonateAnotherEditorInstance() throws Exception {
        var connection = joined();
        send(connection, update(10, UUID.randomUUID(), 0, payload()));
        RealtimeJoinTest.assertError(connection.next(), "DOCUMENT_NOT_ACCESSIBLE");
        assertEquals(4403, connection.closed.get(5, TimeUnit.SECONDS));
        fixture.waitCount(0);
    }

    @Test void unsupportedOwnerEpochClosesAsProtocolError() throws Exception {
        var connection = joined();
        send(connection, update(10, clientId(), 1, payload()));
        RealtimeJoinTest.assertError(connection.next(), "INVALID_BINARY_HEADER");
        assertEquals(4400, connection.closed.get(5, TimeUnit.SECONDS));
    }

    @Test void invalidChecksumIsReportedAndValidRetryReachesDeliveryBoundary() throws Exception {
        var connection = joined();
        byte[] invalid = update(10, clientId(), 0, payload()); invalid[64] ^= 1;
        send(connection, invalid); RealtimeJoinTest.assertError(connection.next(), "CHECKSUM_MISMATCH");
        assertFalse(connection.closed.isDone());
        send(connection, update(10, clientId(), 0, payload()));
        RealtimeJoinTest.assertError(connection.next(), "UNSUPPORTED_MESSAGE_TYPE");
        assertEquals(1, fixture.calls.get());
    }

    @Test void truncatedHeaderClosesAsProtocolError() throws Exception {
        var connection = joined(); send(connection, new byte[63]);
        RealtimeJoinTest.assertError(connection.next(), "INVALID_BINARY_HEADER");
        assertEquals(4400, connection.closed.get(5, TimeUnit.SECONDS));
    }

    @Test void fragmentedMaximumPayloadSurvivesTransportAndAggregationLimits() throws Exception {
        var connection = fixture.connect();
        connection.send(fixture.joinMessage("10"));
        assertFalse(connection.next().path("data").path("contentSyncReady").asBoolean());
        byte[] bytes = update(10, clientId(), 0, new byte[RealtimeBinaryCodec.MAX_UPDATE_BYTES]);
        int split = 32 * 1024;
        connection.ws.sendBinary(ByteBuffer.wrap(bytes, 0, split), false).get(5, TimeUnit.SECONDS);
        connection.ws.sendBinary(ByteBuffer.wrap(bytes, split, bytes.length - split), true).get(5, TimeUnit.SECONDS);
        RealtimeJoinTest.assertError(connection.next(), "UNSUPPORTED_MESSAGE_TYPE");
        assertFalse(connection.closed.isDone()); assertEquals(1, fixture.calls.get());
    }

    private RealtimeJoinTest.Connection joined() throws Exception {
        var connection = fixture.connect(); connection.send(fixture.joinMessage("10"));
        assertEquals("JOIN_ACCEPTED", connection.next().path("type").asText()); return connection;
    }

    private static void send(RealtimeJoinTest.Connection connection, byte[] bytes) throws Exception {
        connection.ws.sendBinary(ByteBuffer.wrap(bytes), true).get(5, TimeUnit.SECONDS);
    }

    private static UUID clientId() { return UUID.fromString(WsTicketServiceTest.data().getClientInstanceId()); }
    private static byte[] payload() { return "123456789".getBytes(StandardCharsets.US_ASCII); }

    private static byte[] update(long documentId, UUID clientId, long epoch, byte[] payload) {
        var crc = new CRC32C(); crc.update(payload);
        return ByteBuffer.allocate(64 + payload.length)
                .putShort((short) 0x4358).put((byte) 0).put((byte) 1).put((byte) 1).put((byte) 0)
                .putShort((short) 64).putLong(documentId).putLong(epoch).putLong(0)
                .putLong(clientId.getMostSignificantBits()).putLong(clientId.getLeastSignificantBits())
                .putLong(1).putInt(payload.length).putInt((int) crc.getValue()).put(payload).array();
    }
}
