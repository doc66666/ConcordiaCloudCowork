package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeBinaryCodec;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class RealtimeBinaryCodecTest {
    // 固定 big-endian 向量：文档 10，epoch/serverSeq 0，clientSeq 1。
    // payload 是标准 CRC32C 校验向量 "123456789"（0xe3069283），不是 Yjs 语义测试。
    private static final byte[] VECTOR = HexFormat.of().parseHex(
            "4358000101000040" + "000000000000000a" + "0000000000000000"
                    + "0000000000000000" + "123e4567e89b12d3a456426614174000"
                    + "0000000000000001" + "00000009e3069283" + "313233343536373839");

    @Test void fixedVectorProducesOneDtoWithoutMovingIndexesOrOwningBuffer() {
        var buffer = Unpooled.buffer().writeZero(7).writeBytes(VECTOR);
        buffer.readerIndex(7);
        var update = RealtimeBinaryCodec.decodeClientUpdate(buffer);
        assertEquals(7, buffer.readerIndex()); assertEquals(7 + VECTOR.length, buffer.writerIndex());
        assertEquals(1, buffer.refCnt());
        assertEquals(10, update.getDocumentId()); assertEquals(0, update.getOwnerEpoch());
        assertEquals("123e4567-e89b-12d3-a456-426614174000", update.getClientInstanceId());
        assertEquals(1, update.getClientSeq());
        buffer.setByte(7 + 64, 0); buffer.release();
        assertArrayEquals("123456789".getBytes(StandardCharsets.US_ASCII), update.getPayload());
    }

    @Test void worksWithDirectAndCompositeBuffers() {
        var direct = Unpooled.directBuffer().writeBytes(VECTOR);
        var composite = Unpooled.compositeBuffer().addComponents(true,
                Unpooled.wrappedBuffer(VECTOR, 0, 66), Unpooled.wrappedBuffer(VECTOR, 66, VECTOR.length - 66));
        try {
            assertArrayEquals(RealtimeBinaryCodec.decodeClientUpdate(direct).getPayload(),
                    RealtimeBinaryCodec.decodeClientUpdate(composite).getPayload());
            assertEquals(0, direct.readerIndex()); assertEquals(0, composite.readerIndex());
        } finally { direct.release(); composite.release(); }
    }

    @Test void rejectsMissingAndTruncatedHeaders() {
        assertEquals(RealtimeErrorCode.INVALID_BINARY_HEADER,
                assertThrows(RealtimeRequestException.class, () -> RealtimeBinaryCodec.decodeClientUpdate(null)).getCode());
        for (int size : new int[]{0, 1, 8, 63}) {
            var buffer = Unpooled.wrappedBuffer(VECTOR, 0, size);
            try { assertCode(RealtimeErrorCode.INVALID_BINARY_HEADER, buffer); }
            finally { buffer.release(); }
        }
    }

    @Test void rejectsBadMagicHeaderSizeAndProtocolVersion() {
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setByte(0, 0));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setShort(6, 65));
        mutated(RealtimeErrorCode.PROTOCOL_VERSION_UNSUPPORTED, b -> b.setByte(2, 1));
        mutated(RealtimeErrorCode.PROTOCOL_VERSION_UNSUPPORTED, b -> b.setByte(3, 2));
    }

    @Test void rejectsServerDirectionsFlagsAndInvalidMetadata() {
        for (int kind : new int[]{0, 2, 3, 255})
            mutated(RealtimeErrorCode.INVALID_BINARY_KIND, b -> b.setByte(4, kind));
        for (int flags : new int[]{1, 2, 4, 255})
            mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setByte(5, flags));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setLong(8, 0));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setLong(8, -1));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setLong(16, -1));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setLong(24, 1));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> { b.setLong(32, 0); b.setLong(40, 0); });
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setLong(48, 0));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setLong(48, -1));
    }

    @Test void rejectsUnsignedOversizeAndLengthMismatchBeforePayloadAllocation() {
        mutated(RealtimeErrorCode.UPDATE_TOO_LARGE, b -> b.setInt(56, -1));
        mutated(RealtimeErrorCode.UPDATE_TOO_LARGE, b -> b.setInt(56, RealtimeBinaryCodec.MAX_UPDATE_BYTES + 1));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setInt(56, 0));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.setInt(56, 8));
        mutated(RealtimeErrorCode.INVALID_BINARY_HEADER, b -> b.writeByte(0));
        mutated(RealtimeErrorCode.UPDATE_TOO_LARGE,
                b -> b.writeZero(RealtimeBinaryCodec.MAX_UPDATE_BYTES));
    }

    @Test void detectsCorruptedPayloadOrChecksum() {
        mutated(RealtimeErrorCode.CHECKSUM_MISMATCH, b -> b.setByte(64, 0));
        mutated(RealtimeErrorCode.CHECKSUM_MISMATCH, b -> b.setInt(60, 0));
    }

    private static void mutated(RealtimeErrorCode expected, Consumer<ByteBuf> change) {
        var buffer = Unpooled.buffer().writeBytes(VECTOR);
        try { change.accept(buffer); assertCode(expected, buffer); }
        finally { buffer.release(); }
    }

    private static void assertCode(RealtimeErrorCode expected, ByteBuf buffer) {
        int index = buffer.readerIndex();
        assertEquals(expected, assertThrows(RealtimeRequestException.class,
                () -> RealtimeBinaryCodec.decodeClientUpdate(buffer)).getCode());
        assertEquals(index, buffer.readerIndex()); assertEquals(1, buffer.refCnt());
    }
}
