package com.concordia.cloudcowork.collaborationservice.monitoring;

import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** HTTP 存活不代表 Netty 监听仍在。这里只检查本机监听，不访问共享依赖。 */
@Component("realtimeListener")
@Profile("realtime-dev")
public class RealtimeListenerHealthIndicator implements HealthIndicator {
    private final RealtimeServer server;

    public RealtimeListenerHealthIndicator(RealtimeServer server, DocumentMetrics metrics) {
        this.server = server;
        metrics.gauge("ccw.realtime.listener.up", "Local Netty listener active; not end-to-end dependency health",
                () -> server.isListening() ? 1 : 0);
    }

    @Override public Health health() {
        return server.isListening() ? Health.up().build() : Health.down().build();
    }
}
