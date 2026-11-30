package com.concordia.cloudcowork.collaborationservice.protocol;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.JoinDocumentDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;

/** JSON 是协议封装，不再添加一组 envelope/snapshot/converter 业务对象。 */
@Component
public class RealtimeMessageCodec {
    public static final int MAX_CONTROL_BYTES = 32 * 1024;
    public static final String UUID_PATTERN = "(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private final ObjectMapper json = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16)
                    .maxStringLength(8192).maxNumberLength(20).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    public JsonNode decode(String text) {
        try {
            JsonNode root = json.readTree(text);
            if (root == null || !root.isObject() || fieldCount(root) > 128
                    || !root.path("v").isString() || !root.path("type").isString()
                    || !root.path("requestId").isString() || !root.path("data").isObject()
                    || !root.path("requestId").asText().matches(UUID_PATTERN)
                    || !root.path("type").asText().matches("[A-Z][A-Z0-9_]{0,31}")) throw malformed();
            if (!"0.1".equals(root.path("v").asText())) {
                throw new RealtimeRequestException(RealtimeErrorCode.PROTOCOL_VERSION_UNSUPPORTED,
                        "Unsupported protocol version");
            }
            return root;
        } catch (RealtimeRequestException e) { throw e; }
        catch (RuntimeException e) { throw malformed(); }
    }

    public JoinDocumentDto joinData(JsonNode data) {
        if (!data.path("documentId").isString() || !data.path("clientInstanceId").isString()
                || !data.path("lastSeenServerSeq").isString() || !data.path("schemaVersion").isInt())
            throw malformed();
        try { return json.treeToValue(data, JoinDocumentDto.class); }
        catch (RuntimeException e) { throw malformed(); }
    }

    public String encode(String type, String requestId, Object data) {
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put("v", "0.1"); envelope.put("type", type);
        envelope.put("requestId", requestId); envelope.put("data", data);
        return json.writeValueAsString(envelope);
    }

    private static int fieldCount(JsonNode node) {
        int count = node.isObject() ? node.size() : 0;
        for (JsonNode child : node) {
            count += fieldCount(child);
            if (count > 128) return count;
        }
        return count;
    }

    private static RealtimeRequestException malformed() {
        return new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, "Invalid control message");
    }
}
