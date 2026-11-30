package com.concordia.cloudcowork.collaborationservice.protocol;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import io.netty.buffer.ByteBuf;

import java.util.UUID;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * 实时协议 v0.1 的客户端二进制帧解析工具。无状态，不需要 Spring Bean。
 * 只验证外层协议，不解析/合并 Yjs 内容，不检查权限，不发送 ACK。
 */
public final class RealtimeBinaryCodec {
    public static final int HEADER_BYTES = 64;
    public static final int MAX_UPDATE_BYTES = 1024 * 1024;
    public static final int MAX_FRAME_BYTES = HEADER_BYTES + MAX_UPDATE_BYTES;
    public static final int CLIENT_UPDATE_KIND = 0x01;
    public static final int SERVER_UPDATE_KIND = 0x02;

    private RealtimeBinaryCodec() { }

    /** 每个更新只编码一次，所有连接只读共享这个 byte[]；各自创建独立的出站帧包装。 */
    public static byte[] encodeServerUpdate(ServerUpdateDto update) {
        if (update == null || update.getDocumentId() <= 0 || update.getServerSeq() <= 0
                || update.getClientSeq() <= 0 || update.getClientInstanceId() == null
                || !update.getClientInstanceId().matches(RealtimeMessageCodec.UUID_PATTERN)
                || update.getPayload() == null || update.getPayload().length == 0
                || update.getPayload().length > MAX_UPDATE_BYTES) {
            throw new IllegalArgumentException("Invalid server update");
        }
        UUID client = UUID.fromString(update.getClientInstanceId());
        if (client.equals(new UUID(0, 0))) throw new IllegalArgumentException("Invalid client instance");
        byte[] payload = update.getPayload();
        var crc = new CRC32C(); crc.update(payload);
        // ownerEpoch 当前固定 0；flags=0 表示实时更新，后续历史回放另加 CATCH_UP 编码入口。
        return ByteBuffer.allocate(HEADER_BYTES + payload.length)
                .putShort((short) 0x4358).put((byte) 0).put((byte) 1)
                .put((byte) SERVER_UPDATE_KIND).put((byte) 0).putShort((short) HEADER_BYTES)
                .putLong(update.getDocumentId()).putLong(0).putLong(update.getServerSeq())
                .putLong(client.getMostSignificantBits()).putLong(client.getLeastSignificantBits())
                .putLong(update.getClientSeq()).putInt(payload.length).putInt((int) crc.getValue())
                .put(payload).array();
    }

    /** 不改变 readerIndex/writerIndex，不 retain/release；返回的 payload 是独立拷贝。 */
    public static ClientUpdateDto decodeClientUpdate(ByteBuf buffer) {
        if (buffer == null || buffer.readableBytes() < HEADER_BYTES) throw invalidHeader();
        int start = buffer.readerIndex();
        // 偏移量相对当前可读区域；不能假定 readerIndex 一定为 0。
        if (buffer.getUnsignedByte(start) != 0x43 || buffer.getUnsignedByte(start + 1) != 0x58)
            throw invalidHeader();
        if (buffer.getUnsignedByte(start + 2) != 0 || buffer.getUnsignedByte(start + 3) != 1)
            throw error(RealtimeErrorCode.PROTOCOL_VERSION_UNSUPPORTED, "Unsupported binary protocol version");
        if (buffer.getUnsignedShort(start + 6) != HEADER_BYTES) throw invalidHeader();

        long payloadLength = buffer.getUnsignedInt(start + 56);
        // 必须先检查 unsigned 长度和上限，再转换成 int 或分配 payload 数组。
        if (payloadLength > MAX_UPDATE_BYTES || buffer.readableBytes() > MAX_FRAME_BYTES)
            throw error(RealtimeErrorCode.UPDATE_TOO_LARGE, "Document update is too large");
        if (payloadLength == 0 || payloadLength != buffer.readableBytes() - HEADER_BYTES) throw invalidHeader();
        if (buffer.getUnsignedByte(start + 4) != CLIENT_UPDATE_KIND)
            throw error(RealtimeErrorCode.INVALID_BINARY_KIND, "Expected a client update");
        // CATCH_UP / ORIGIN_SELF 仅供服务端发送；客户端不能设置这些标志。
        if (buffer.getUnsignedByte(start + 5) != 0) throw invalidHeader();

        long documentId = buffer.getLong(start + 8);
        long ownerEpoch = buffer.getLong(start + 16);
        long serverSeq = buffer.getLong(start + 24);
        long clientMost = buffer.getLong(start + 32);
        long clientLeast = buffer.getLong(start + 40);
        long clientSeq = buffer.getLong(start + 48);
        if (documentId <= 0 || ownerEpoch < 0 || serverSeq != 0 || clientSeq <= 0
                || (clientMost == 0 && clientLeast == 0)) throw invalidHeader();

        int size = (int) payloadLength;
        int payloadStart = start + HEADER_BYTES;
        var crc = new CRC32C();
        // nioBuffers 支持堆内存、直接内存和 CompositeByteBuf，不需要 array()。
        for (var part : buffer.nioBuffers(payloadStart, size)) crc.update(part);
        if (crc.getValue() != buffer.getUnsignedInt(start + 60))
            throw error(RealtimeErrorCode.CHECKSUM_MISMATCH, "Document update checksum does not match");

        byte[] payload = new byte[size];
        buffer.getBytes(payloadStart, payload);
        var update = new ClientUpdateDto();
        update.setDocumentId(documentId);
        update.setOwnerEpoch(ownerEpoch);
        update.setClientInstanceId(new UUID(clientMost, clientLeast).toString());
        update.setClientSeq(clientSeq);
        update.setPayload(payload);
        return update;
    }

    private static RealtimeRequestException invalidHeader() {
        return error(RealtimeErrorCode.INVALID_BINARY_HEADER, "Invalid client update header");
    }

    private static RealtimeRequestException error(RealtimeErrorCode code, String message) {
        return new RealtimeRequestException(code, message);
    }
}
