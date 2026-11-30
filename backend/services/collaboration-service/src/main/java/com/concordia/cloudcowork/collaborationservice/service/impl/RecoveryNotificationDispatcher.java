package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentFeignClient;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentRecoveryMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

/** 只负责耐久交接到 Core 现有聊天 outbox，不占用编辑/恢复线程。 */
@Component
@ConditionalOnProperty(prefix="app.document-log", name="enabled", havingValue="true")
public class RecoveryNotificationDispatcher {
    private static final Logger log = LoggerFactory.getLogger(RecoveryNotificationDispatcher.class);
    private final DocumentRecoveryMapper tasks;
    private final CoreDocumentFeignClient core;
    private final ObjectMapper json;
    private final String token;
    private final long interval;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "recovery-notification"));

    public RecoveryNotificationDispatcher(DocumentRecoveryMapper tasks, CoreDocumentFeignClient core,
            ObjectMapper json, @Value("${app.realtime.internal-service-token:}") String token,
            @Value("${app.document-log.notification-interval-ms:1000}") long interval) {
        if (interval < 100 || interval > 60000) throw new IllegalArgumentException("Invalid notification interval");
        this.tasks=tasks; this.core=core; this.json=json; this.token=token; this.interval=interval;
    }
    @PostConstruct void start() { timer.scheduleWithFixedDelay(this::dispatch,interval,interval,TimeUnit.MILLISECONDS); }
    @PreDestroy void stop() { timer.shutdownNow(); }

    public void dispatch() {
        try {
            UUID claim=UUID.randomUUID();
            for (var row:tasks.claimNotifications(claim)) {
                if (Thread.currentThread().isInterrupted()) return;
                UUID id=(UUID) row.get("recovery_id");
                try {
                    var response=core.recoveryNotification(((Number)row.get("document_id")).longValue(),
                            Map.of("recoveryId",id.toString(),"status",row.get("status").toString()),token);
                    if (response == null || response.getStatusCode().value()!=200 || response.getBody()==null
                            || response.getBody().length()>4096) throw new IllegalStateException("Invalid handoff response");
                    var body=json.readTree(response.getBody());
                    if (!"OK".equals(body.path("code").asText()) || !body.path("data").path("accepted").asBoolean())
                        throw new IllegalStateException("Handoff was not acknowledged");
                    tasks.notificationHandedOff(id,claim);
                } catch (Exception e) {
                    tasks.retryNotification(id,claim,e.getClass().getSimpleName());
                    log.warn("Recovery notification {} deferred: {}",id,e.getClass().getSimpleName());
                }
            }
        } catch (Exception e) { log.warn("Recovery notification cycle deferred: {}",e.getClass().getSimpleName()); }
    }
}
