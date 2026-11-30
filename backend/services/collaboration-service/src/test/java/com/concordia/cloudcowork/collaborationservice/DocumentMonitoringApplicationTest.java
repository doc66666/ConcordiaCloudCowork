package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentStoreMetrics;
import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "COLLAB_CONTENT_IT", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.server.port=0", "app.realtime.port=0", "spring.cloud.nacos.discovery.enabled=false"})
@ActiveProfiles({"content", "realtime-dev", "observability"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DocumentMonitoringApplicationTest {
    private static final String SCOPE = "metrics-" + UUID.randomUUID().toString().substring(0, 16);
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.document-log.scope", () -> SCOPE);
    }
    @LocalServerPort int port;
    @Autowired Environment environment;
    @Autowired RealtimeServer server;
    @Autowired DocumentStoreMetrics sampler;

    @Test void isolatedManagementEndpointExposesMetricsAndDetectsStoppedNettyWithoutFailingLiveness() throws Exception {
        int managementPort = Integer.parseInt(environment.getRequiredProperty("local.management.port"));
        assertNotEquals(port, managementPort);
        assertEquals("127.0.0.1", environment.getRequiredProperty("management.server.address"));
        sampler.sampleOnce();
        try (var client = HttpClient.newHttpClient()) {
            assertEquals(404, get(client, port, "/actuator/prometheus").statusCode());
            assertEquals(404, get(client, port, "/actuator/metrics").statusCode());
            var metrics = get(client, managementPort, "/actuator/prometheus");
            assertEquals(200, metrics.statusCode());
            assertTrue(metrics.body().contains("ccw_document_operation_seconds_bucket"));
            assertTrue(metrics.body().contains("ccw_document_worker_queue_capacity"));
            assertTrue(metrics.body().contains("ccw_document_store_sample_success"));
            assertFalse(metrics.body().contains("document_id="));
            assertFalse(metrics.body().contains("password="));
            assertEquals(200, get(client, managementPort, "/actuator/health/readiness").statusCode());
            server.stop();
            var readiness = get(client, managementPort, "/actuator/health/readiness");
            assertEquals(503, readiness.statusCode()); assertTrue(readiness.body().contains("DOWN"));
            assertEquals(200, get(client, managementPort, "/actuator/health/liveness").statusCode());
            assertEquals(200, get(client, managementPort, "/actuator/prometheus").statusCode());
            assertEquals(404, get(client, managementPort, "/actuator/env").statusCode());
        }
    }

    private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
