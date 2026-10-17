package com.concordia.cloudcowork.collaborationservice.client;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** 内部无状态编解码服务；不持有连接，不访问 Core 数据库。 */
@Component
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class YjsCodecClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private final String url;
    private final String token;
    public YjsCodecClient(@Value("${app.document-log.codec.url}") String url,
                          @Value("${app.document-log.codec.token}") String token) {
        if (token.isBlank()) throw new IllegalArgumentException("Codec service token is required");
        this.url = url; this.token = token;
    }
    public void validate(byte[] update) { call("/validate", Map.of("update", Base64.getEncoder().encodeToString(update))); }
    public byte[] merge(byte[] snapshot, List<byte[]> updates) {
        String body = call("/merge", Map.of("snapshot", Base64.getEncoder().encodeToString(snapshot),
                "updates", updates.stream().map(Base64.getEncoder()::encodeToString).toList()));
        return Base64.getDecoder().decode(json.readTree(body).path("snapshot").asText());
    }
    private String call(String path, Object body) {
        try {
            var request = HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json").header("X-Codec-Token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 400 || response.statusCode() == 413)
                throw new RealtimeRequestException(RealtimeErrorCode.INVALID_BINARY_HEADER, "Invalid or oversized Yjs content");
            if (response.statusCode() != 200) throw new IllegalStateException("Codec unavailable");
            return response.body();
        } catch (RealtimeRequestException e) { throw e; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (Exception e) { throw unavailable(); }
    }
    private RealtimeRequestException unavailable() {
        return new RealtimeRequestException(RealtimeErrorCode.PERSISTENCE_UNAVAILABLE, "Yjs codec unavailable");
    }
}
