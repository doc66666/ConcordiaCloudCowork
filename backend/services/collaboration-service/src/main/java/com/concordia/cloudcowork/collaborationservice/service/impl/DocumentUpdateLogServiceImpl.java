package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentUpdateAppendResultDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentWatermarksDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.DocumentUpdateAppendStatus;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeBinaryCodec;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateLogService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.Map;

@Service
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentUpdateLogServiceImpl implements DocumentUpdateLogService {
    private final RedisTemplate<String, byte[]> redis;
    private final DefaultRedisScript<List> appendScript;
    private final DocumentUpdateLogKeys keys;

    @SuppressWarnings("rawtypes")
    public DocumentUpdateLogServiceImpl(
            @Qualifier("documentLogRedisTemplate") RedisTemplate<String, byte[]> redis,
            @Qualifier("appendDocumentUpdateScript") DefaultRedisScript<List> appendScript,
            DocumentUpdateLogKeys keys) {
        this.redis = redis;
        this.appendScript = appendScript;
        this.keys = keys;
    }

    @Override
    public DocumentUpdateAppendResultDto append(ClientUpdateDto update) {
        validate(update);
        try {
            long documentId = update.getDocumentId();
            List<String> scriptKeys = List.of(
                    keys.updates(documentId), keys.head(documentId), keys.dedup(documentId), keys.generation(documentId), keys.agentEditLease(documentId));
            String clientId = UUID.fromString(update.getClientInstanceId()).toString();
            String clientSeq = Long.toString(update.getClientSeq());
            byte[] payload = update.getPayload();
            String hash = payloadSha256(payload);

            // key 使用 String 序列化；全部 ARGV 使用 byte[] 序列化。
            // 只有文本元数据转 UTF-8，Yjs payload 始终保留原始字节。
            List<?> result = redis.execute(appendScript, scriptKeys,
                    clientId.getBytes(StandardCharsets.UTF_8),
                    clientSeq.getBytes(StandardCharsets.UTF_8),
                    hash.getBytes(StandardCharsets.UTF_8),
                    payload, bytes(update.getGeneration()), bytes(update.getAgentEditIdentity()), bytes(update.getExpectedHead()));
            return toResult(result);
        } catch (DataAccessException e) {
            // Redis 超时不证明未写入；调用者必须保留原身份与 payload，稍后进行幂等重试。
            throw storageUnavailable();
        }
    }

    @Override
    public List<ServerUpdateDto> readAfter(long documentId, long afterServerSeq, int batchSize) {
        if (documentId <= 0 || afterServerSeq < 0 || batchSize < 1 || batchSize > 8) {
            throw new IllegalArgumentException("Expected positive document ID, nonnegative cursor and batch size 1..8");
        }
        return readBatch(documentId, afterServerSeq, batchSize, 8 * 1024 * 1024);
    }

    @Override public List<ServerUpdateDto> readForArchive(long documentId, long afterServerSeq, int batchSize, int maxBytes) {
        if (documentId <= 0 || afterServerSeq < 0 || batchSize < 1 || batchSize > 64
                || maxBytes < RealtimeBinaryCodec.MAX_UPDATE_BYTES || maxBytes > 8 * 1024 * 1024)
            throw new IllegalArgumentException("Archive batch must be 1..64 records and 1..8 MiB");
        return readBatch(documentId, afterServerSeq, batchSize, maxBytes);
    }

    private List<ServerUpdateDto> readBatch(long documentId, long afterServerSeq, int batchSize, int maxBytes) {
        try {
            byte[] headBytes = redis.opsForValue().get(keys.head(documentId));
            if (headBytes == null) throw storageUnavailable();
            long head = "0".equals(text(headBytes)) ? 0 : positiveSequence(headBytes);
            if (head < afterServerSeq) throw resyncRequired();
            if (head == afterServerSeq) return List.of();

            // XREAD 没有共享消费组；每个节点传入自己的游标，各自获取完整更新。
            var records = redis.<String, byte[]>opsForStream().read(
                    StreamReadOptions.empty().count(batchSize),
                    StreamOffset.create(keys.updates(documentId), ReadOffset.from(afterServerSeq + "-0")));
            if (records == null || records.isEmpty()) throw resyncRequired();
            var result = new ArrayList<ServerUpdateDto>();
            int payloadBytes = 0;
            long previous = afterServerSeq;
            for (var record : records) {
                var fields = record.getValue();
                long sequence = positiveSequence(fields.get("serverSeq"));
                if (!record.getId().getValue().equals(sequence + "-0")) throw storageUnavailable();
                // XADD 已发生而 head 尚未登记的尾记录，留到下一轮再读，不能提前推进游标。
                if (sequence > head) break;
                if (previous == Long.MAX_VALUE || sequence != previous + 1) throw resyncRequired();
                String clientId = text(fields.get("clientInstanceId"));
                if (!clientId.matches(RealtimeMessageCodec.UUID_PATTERN)
                        || new UUID(0, 0).toString().equals(clientId)) throw storageUnavailable();
                long clientSeq = positiveSequence(fields.get("clientSeq"));
                byte[] payload = fields.get("payload");
                if (payload == null || payload.length == 0 || payload.length > RealtimeBinaryCodec.MAX_UPDATE_BYTES
                        || !payloadSha256(payload).equals(text(fields.get("payloadSha256")))) throw storageUnavailable();
                if (payloadBytes + payload.length > maxBytes) break;
                payloadBytes += payload.length;
                var update = new ServerUpdateDto();
                update.setDocumentId(documentId); update.setServerSeq(sequence);
                update.setClientInstanceId(clientId); update.setClientSeq(clientSeq); update.setPayload(payload);
                result.add(update);
                previous = sequence;
            }
            if (result.isEmpty()) throw resyncRequired();
            return List.copyOf(result);
        } catch (DataAccessException e) {
            throw storageUnavailable();
        }
    }

    private static RealtimeRequestException resyncRequired() {
        return new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,
                "Document update history requires resynchronization");
    }

    @Override public Long head(long documentId) {
        byte[] value = redis.opsForValue().get(keys.head(documentId));
        return value == null ? null : Long.parseLong(new String(value, StandardCharsets.UTF_8));
    }
    @Override public DocumentWatermarksDto watermarks(long documentId) {
        try {
            // 一个 Redis 命令、同一个 hash slot。Lua 追加/删除/恢复不能插入 MGET 内部。
            var values = redis.opsForValue().multiGet(List.of(
                    keys.generation(documentId), keys.head(documentId), keys.archived(documentId)));
            if (values == null || values.size() != 3 || values.get(0) == null) throw resyncRequired();
            String generation = text(values.get(0));
            if ("DELETED".equals(generation)) throw documentDeleted();
            if ("RECOVERING".equals(generation) || values.get(1) == null) throw resyncRequired();
            long head = Long.parseLong(text(values.get(1)));
            long archived = values.get(2) == null ? 0 : Long.parseLong(text(values.get(2)));
            if (generation.isBlank() || head < 0 || archived < 0 || archived > head) throw resyncRequired();
            return new DocumentWatermarksDto(generation, head, archived);
        } catch (DataAccessException | NumberFormatException e) {
            throw storageUnavailable();
        }
    }
    @Override public String generation(long documentId) {
        byte[] value=redis.opsForValue().get(keys.generation(documentId));
        if(value==null) throw resyncRequired();
        if("DELETED".equals(new String(value,StandardCharsets.UTF_8))) throw documentDeleted();
        return new String(value,StandardCharsets.UTF_8);
    }
    @Override public long archived(long documentId) {
        byte[] value = redis.opsForValue().get(keys.archived(documentId));
        return value == null ? 0 : Long.parseLong(new String(value, StandardCharsets.UTF_8));
    }
    @Override public void beginRecovery(long documentId) {
        var script = new DefaultRedisScript<Long>("""
                if redis.call('GET', KEYS[4]) == 'DELETED' then return -2 end
                if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
                if redis.call('GET', KEYS[4]) ~= 'RECOVERING'
                   and redis.call('EXISTS', KEYS[2], KEYS[3]) > 0 then return -1 end
                redis.call('SET', KEYS[4], 'RECOVERING')
                redis.call('DEL', KEYS[2], KEYS[3], KEYS[5])
                return 1
                """, Long.class);
        Long result=redis.execute(script,List.of(keys.head(documentId),keys.updates(documentId),
                keys.dedup(documentId),keys.generation(documentId),keys.archived(documentId)));
        if(Long.valueOf(-2).equals(result)) throw documentDeleted();
        if(!Long.valueOf(1).equals(result)) throw storageUnavailable();
    }
    @Override public void restore(ServerUpdateDto update, boolean includePayload) {
        long id = update.getDocumentId();
        String sha = payloadSha256(update.getPayload());
        if (includePayload) redis.opsForStream().add(StreamRecords.newRecord().in(keys.updates(id))
                .withId(RecordId.of(update.getServerSeq() + "-0")).ofMap(Map.of(
                        "serverSeq", bytes(update.getServerSeq()), "clientInstanceId", bytes(update.getClientInstanceId()),
                        "clientSeq", bytes(update.getClientSeq()), "payloadSha256", bytes(sha), "payload", update.getPayload())));
        redis.opsForHash().put(keys.dedup(id), update.getClientInstanceId() + ":" + update.getClientSeq(),
                bytes(update.getServerSeq() + ":" + sha));
    }
    @Override public void finishRecovery(long documentId, long sequence) {
        // head 是对外可写的发布开关，最后设置；恢复中途失败，下次持有 PG 行锁的调用者会重建。
        redis.opsForValue().multiSet(Map.of(keys.archived(documentId),bytes(sequence),
                keys.generation(documentId),bytes(UUID.randomUUID()),keys.head(documentId),bytes(sequence)));
    }
    @Override public void markArchived(long documentId, long sequence) {
        // 在同一文档 PG 行锁内调用，Redis 故障不能改变已经提交的 PG 事实。
        redis.opsForValue().set(keys.archived(documentId), bytes(sequence));
        // 只裁剪已归档内容，保留最近 128 条；dedup 继续保留，支持旧身份的幂等重试。
        long firstRetained = Math.max(1, sequence - 127);
        redis.execute((RedisCallback<Object>) connection -> connection.execute("XTRIM",
                bytes(keys.updates(documentId)), bytes("MINID"), bytes(firstRetained + "-0")));
    }
    @Override public void deleteDocument(long id) {
        var script=new DefaultRedisScript<Long>("""
                redis.call('SET',KEYS[1],'DELETED')
                redis.call('UNLINK',KEYS[2],KEYS[3],KEYS[4],KEYS[5],KEYS[6],KEYS[7])
                return 1
                """,Long.class);
        if(!Long.valueOf(1).equals(redis.execute(script,List.of(keys.generation(id),keys.updates(id),
                keys.head(id),keys.dedup(id),keys.archived(id),keys.presenceMembers(id),keys.presenceExpires(id))))) throw storageUnavailable();
    }
    @Override public void quarantine(long id, String recoveryId) {
        var script = new DefaultRedisScript<Long>("""
                local generation = redis.call('GET', KEYS[5])
                if generation == 'DELETED' then return -2 end
                -- A retry after a crash must not overwrite the original evidence.
                if redis.call('EXISTS', KEYS[10]) == 1 then
                    if generation ~= 'RECOVERING' then return -1 end
                else
                    redis.call('SET', KEYS[10], generation or 'MISSING')
                end
                redis.call('SET', KEYS[5], 'RECOVERING')
                for i=1,4 do
                    if redis.call('EXISTS', KEYS[i]) == 1 then
                        if redis.call('EXISTS', KEYS[i+5]) == 1 then return -1 end
                        redis.call('RENAME', KEYS[i], KEYS[i+5])
                    end
                end
                return 1
                """, Long.class);
        var names = List.of("updates", "head", "dedup", "archived", "generation");
        var scriptKeys = new ArrayList<>(List.of(keys.updates(id), keys.head(id), keys.dedup(id), keys.archived(id), keys.generation(id)));
        names.forEach(name -> scriptKeys.add(keys.recoveryEvidence(id, recoveryId, name)));
        Long result = redis.execute(script, scriptKeys);
        if (Long.valueOf(-2).equals(result)) throw documentDeleted();
        if (!Long.valueOf(1).equals(result)) throw storageUnavailable();
    }
    public static RealtimeRequestException documentDeleted() {
        return new RealtimeRequestException(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,"Document has been deleted");
    }
    private static byte[] bytes(Object value) { return value.toString().getBytes(StandardCharsets.UTF_8); }

    private static void validate(ClientUpdateDto update) {
        if (update == null || update.getDocumentId() <= 0 || update.getClientSeq() <= 0
                || update.getOwnerEpoch() != 0 || update.getClientInstanceId() == null
                || !update.getClientInstanceId().matches(RealtimeMessageCodec.UUID_PATTERN)
                || new UUID(0, 0).toString().equals(update.getClientInstanceId())
                || update.getPayload() == null || update.getPayload().length == 0) {
            throw new RealtimeRequestException(RealtimeErrorCode.INVALID_BINARY_HEADER, "Invalid document update");
        }
        if (update.getPayload().length > RealtimeBinaryCodec.MAX_UPDATE_BYTES) {
            throw new RealtimeRequestException(RealtimeErrorCode.UPDATE_TOO_LARGE, "Document update is too large");
        }
    }

    private static String payloadSha256(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 模板采用 byte[] 值序列化器，Lua 数组中的每个字符串也以 byte[] 返回。 */
    private static DocumentUpdateAppendResultDto toResult(List<?> result) {
        if (result == null || result.isEmpty()) throw storageUnavailable();
        String status = text(result.get(0));
        if ("APPENDED".equals(status) || "DUPLICATE".equals(status)) {
            if (result.size() != 2) throw storageUnavailable();
            long sequence = positiveSequence(result.get(1));
            var dto = new DocumentUpdateAppendResultDto();
            dto.setStatus(DocumentUpdateAppendStatus.valueOf(status));
            dto.setServerSeq(sequence);
            return dto;
        }
        if ("CONFLICT".equals(status)) {
            if (result.size() != 2) throw storageUnavailable();
            positiveSequence(result.get(1));
            throw new RealtimeRequestException(RealtimeErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "An update identity cannot be reused with different content");
        }
        if ("INVALID_ARGUMENT".equals(status)) {
            throw new RealtimeRequestException(RealtimeErrorCode.INTERNAL_ERROR, "Document log request was rejected");
        }
        if (java.util.Set.of("FILE_EDIT_BUSY","FILE_EDIT_LEASE_LOST","DOCUMENT_VERSION_CONFLICT").contains(status))
            throw new RealtimeRequestException(RealtimeErrorCode.valueOf(status),status);
        if ("GENERATION_CHANGED".equals(status)) throw resyncRequired();
        if ("DOCUMENT_DELETED".equals(status)) throw documentDeleted();
        // CORRUPT / RECOVERY_REQUIRED / SEQUENCE_EXHAUSTED / WRITE_FAILED / 未知结果均禁止确认成功。
        throw storageUnavailable();
    }

    private static String text(Object value) {
        if (!(value instanceof byte[] bytes)) throw storageUnavailable();
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static long positiveSequence(Object value) {
        String number = text(value);
        if (number.length() > 19 || !number.matches("[1-9][0-9]*")) throw storageUnavailable();
        try { return Long.parseLong(number); }
        catch (NumberFormatException e) { throw storageUnavailable(); }
    }

    private static RealtimeRequestException storageUnavailable() {
        return new RealtimeRequestException(RealtimeErrorCode.PERSISTENCE_UNAVAILABLE,
                "Document log is unavailable or requires recovery");
    }
}
