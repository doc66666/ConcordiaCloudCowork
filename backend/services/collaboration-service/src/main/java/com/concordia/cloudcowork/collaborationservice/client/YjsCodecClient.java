package com.concordia.cloudcowork.collaborationservice.client;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 内部无状态编解码服务；不持有连接，不访问 Core 数据库。 */
@Component
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class YjsCodecClient implements AutoCloseable {
    private final CloseableHttpClient http;
    private static final int MAX_RESPONSE_BYTES = 12 * 1024 * 1024;
    private final JsonMapper json = JsonMapper.builder().build();
    private final String url;
    private final String token;
    public YjsCodecClient(@Value("${app.document-log.codec.url}") String url,
                          @Value("${app.document-log.codec.token}") String token) {
        if (token.isBlank()) throw new IllegalArgumentException("Codec service token is required");
        this.url = url; this.token = token;
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(8).setMaxConnPerRoute(8)
                .setDefaultSocketConfig(SocketConfig.custom().setTcpNoDelay(true).build())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(2)).setSocketTimeout(Timeout.ofSeconds(5)).build())
                .build();
        http = HttpClients.custom().setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofMilliseconds(500))
                        .setResponseTimeout(Timeout.ofSeconds(5)).build())
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement()
                .disableContentCompression().build();
    }
    public void validate(byte[] update) { call("/validate", Map.of("update", Base64.getEncoder().encodeToString(update))); }
    public String materialize(byte[] snapshot) {
        String body=call("/materialize",Map.of("snapshot",Base64.getEncoder().encodeToString(snapshot),"updates",List.of()));
        var value=json.readTree(body).get("text");
        if(value==null || !value.isString()) throw unavailable();
        return value.asString();
    }
    public byte[] merge(byte[] snapshot, List<byte[]> updates) {
        String body = call("/merge", Map.of("snapshot", Base64.getEncoder().encodeToString(snapshot),
                "updates", updates.stream().map(Base64.getEncoder()::encodeToString).toList()));
        return Base64.getDecoder().decode(json.readTree(body).path("snapshot").asText());
    }
    public byte[] mergeSnapshots(byte[] snapshot,byte[] delta) {
        String body=call("/merge-snapshots",Map.of("snapshot",Base64.getEncoder().encodeToString(snapshot),
                "delta",Base64.getEncoder().encodeToString(delta)));
        return Base64.getDecoder().decode(json.readTree(body).path("snapshot").asText());
    }
    private String call(String path, Object body) {
        try {
            var request = new HttpPost(URI.create(url + path));
            request.setHeader("X-Codec-Token", token);
            request.setEntity(new StringEntity(json.writeValueAsString(body), ContentType.APPLICATION_JSON));
            // 一次执行，不自动重试或跳转携带内部凭据；响应回调结束由客户端归还连接。
            return http.execute(request, response -> {
                if (response.getCode() == 400 || response.getCode() == 413)
                    throw new RealtimeRequestException(RealtimeErrorCode.INVALID_BINARY_HEADER, "Invalid or oversized Yjs content");
                if (response.getCode() != 200 || response.getEntity() == null) throw unavailable();
                try (var stream = response.getEntity().getContent()) {
                    byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                    if (bytes.length > MAX_RESPONSE_BYTES) {
                        request.cancel(); // 超限即中止，不在归还连接时继续消费不受控的响应体。
                        throw unavailable();
                    }
                    return new String(bytes, StandardCharsets.UTF_8);
                }
            });
        } catch (RealtimeRequestException e) { throw e; }
        catch (Exception e) { throw unavailable(); }
    }
    @Override @PreDestroy public void close() throws IOException { http.close(); }
    private RealtimeRequestException unavailable() {
        return new RealtimeRequestException(RealtimeErrorCode.PERSISTENCE_UNAVAILABLE, "Yjs codec unavailable");
    }
}
