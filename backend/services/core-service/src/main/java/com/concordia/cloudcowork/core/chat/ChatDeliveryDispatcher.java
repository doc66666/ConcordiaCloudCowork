package com.concordia.cloudcowork.core.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "app.chat.delivery-enabled", havingValue = "true")
public class ChatDeliveryDispatcher {
    private static final Logger log = LoggerFactory.getLogger(ChatDeliveryDispatcher.class);
    private final ChatDeliveryMapper deliveries;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final URI destination;
    private final String token;
    private final JsonMapper json = JsonMapper.builder().build();

    public ChatDeliveryDispatcher(ChatDeliveryMapper deliveries,
            @Value("${app.chat.base-url:http://127.0.0.1:8092}") String baseUrl,
            @Value("${app.chat.internal-service-token:}") String token) {
        if (token.length() < 32) throw new IllegalArgumentException("CHAT_INTERNAL_TOKEN must be at least 32 characters");
        this.deliveries = deliveries;
        this.destination = URI.create(baseUrl.replaceAll("/+$", "") + "/internal/v1/events");
        this.token = token;
    }

    @Scheduled(scheduler = "chatDeliveryScheduler", fixedDelayString = "${app.chat.delivery-interval-ms:1000}")
    public void dispatch() {
        try {
            for (ChatDelivery event : deliveries.claim(UUID.randomUUID())) {
                try {
                    var request = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(2))
                            .header("X-Internal-Chat-Token", token).header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(event.getPayload())).build();
                    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() != 200 || response.body().length() > 4096)
                        throw new IllegalStateException("Invalid Chat acknowledgement");
                    var acknowledgement = json.readTree(response.body());
                    if (!"OK".equals(acknowledgement.path("code").asText())
                            || !acknowledgement.path("data").path("accepted").asBoolean())
                        throw new IllegalStateException("Chat did not acknowledge persistence");
                    if (deliveries.delivered(event) != 1) log.warn("Chat delivery lease lost: {}", event.getEventId());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return; // 租约到期后再领取；不伪造发送失败/成功。
                } catch (Exception failure) {
                    // 不把 token、邀请内容或完整 HTTP 响应写进日志/错误列。
                    deliveries.retry(event, failure.getClass().getSimpleName());
                    log.warn("Chat delivery deferred: event={}, attempt={}, error={}",
                            event.getEventId(), event.getAttempts(), failure.getClass().getSimpleName());
                }
            }
        } catch (Exception failure) {
            log.error("Chat delivery cycle failed: {}", failure.getClass().getSimpleName());
        }
    }
}
