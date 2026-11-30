package com.concordia.cloudcowork.collaborationservice;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentAccessClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Real Spring Feign + LoadBalancer + two HTTP fixtures. Add -Dtest.nacos.server-addr
 * to exercise real Nacos in an isolated group; otherwise use local discovery. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.discovery.register-enabled=false",
        "spring.cloud.loadbalancer.cache.enabled=false",
        "app.realtime.internal-service-token=feign-test-key"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CoreDocumentFeignIntegrationTest {
    static final String GROUP = "feign-test-" + UUID.randomUUID();
    static final String GOOD_BODY = "{\"code\":\"OK\",\"data\":{\"documentId\":10,\"workspaceId\":7,\"role\":\"EDITOR\",\"permissionVersion\":20}}";
    static final List<HttpServer> SERVERS = new ArrayList<>();
    static final AtomicInteger[] CALLS = {new AtomicInteger(), new AtomicInteger()};
    static final AtomicInteger REDIRECT_CALLS = new AtomicInteger();
    static final ExecutorService HTTP_WORKERS = Executors.newVirtualThreadPerTaskExecutor();
    static volatile int status = 200;
    static volatile long delayMillis;
    static volatile String responseBody = GOOD_BODY;
    static NamingService naming;

    @Autowired CoreDocumentAccessClient client;
    @Autowired DiscoveryClient discoveryClient;

    @DynamicPropertySource
    static void discovery(DynamicPropertyRegistry properties) throws Exception {
        String nacosAddress = System.getProperty("test.nacos.server-addr");
        properties.add("spring.cloud.nacos.discovery.enabled", () -> nacosAddress != null);
        properties.add("spring.cloud.nacos.discovery.group", () -> GROUP);
        if (nacosAddress != null) {
            properties.add("spring.cloud.nacos.discovery.server-addr", () -> nacosAddress);
            naming = NacosFactory.createNamingService(nacosAddress);
        }
        try {
            for (int i = 0; i < 2; i++) {
                int index = i;
                var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                SERVERS.add(server);
                server.setExecutor(HTTP_WORKERS);
                server.createContext("/internal/v1/documents/10/access", exchange -> {
                    CALLS[index].incrementAndGet();
                    int code = status;
                    String body = responseBody;
                    String query = exchange.getRequestURI().getQuery();
                    List<String> params = query == null ? List.of() : Arrays.asList(query.split("&"));
                    if (params.size() != 3 || !params.contains("userId=8") || !params.contains("workspaceId=7")
                            || !params.contains("sessionId=11111111-1111-4111-8111-111111111111")) code = 400;
                    if (!"feign-test-key".equals(exchange.getRequestHeaders().getFirst("X-Internal-Service-Token"))) code = 403;
                    try {
                        Thread.sleep(delayMillis);
                        if (code == 302) exchange.getResponseHeaders().set("Location", "http://127.0.0.1:"
                                + server.getAddress().getPort() + "/redirect-target");
                        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(code, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
                server.createContext("/redirect-target", exchange -> {
                    REDIRECT_CALLS.incrementAndGet();
                    byte[] bytes = GOOD_BODY.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
                server.start();
                if (naming == null) {
                    properties.add("spring.cloud.discovery.client.simple.instances.core-service[" + i + "].uri",
                            () -> "http://127.0.0.1:" + server.getAddress().getPort());
                }
            }
            if (naming != null) {
                // One test SDK connection represents two instances: register as a batch.
                // Real application processes each have their own SDK connection.
                List<Instance> instances = SERVERS.stream().map(server -> {
                    var instance = new Instance();
                    instance.setIp("127.0.0.1");
                    instance.setPort(server.getAddress().getPort());
                    instance.setEphemeral(true);
                    return instance;
                }).toList();
                naming.batchRegisterInstance("core-service", GROUP, instances);
            }
        } catch (Exception e) {
            stopFixtures();
            throw e;
        }
    }

    @BeforeEach void reset() throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (discoveryClient.getInstances("core-service").size() != 2 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(2, discoveryClient.getInstances("core-service").size(), "Both fixture instances must be discovered");
        status = 200;
        responseBody = GOOD_BODY;
        delayMillis = 0;
        for (var calls : CALLS) calls.set(0);
        REDIRECT_CALLS.set(0);
    }

    @Test void discoversAndCallsBothInstancesWithRealSpringDecoder() throws Exception {
        if (naming != null) {
            assertEquals(2, naming.selectInstances("core-service", GROUP, true).size());
        }
        for (int i = 0; i < 6; i++) {
            var result = client.check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111");
            assertEquals(10L, result.getDocumentId());
            assertEquals("EDITOR", result.getRole());
            assertEquals(20L, result.getPermissionVersion());
        }
        assertTrue(CALLS[0].get() > 0, "First instance must receive requests");
        assertTrue(CALLS[1].get() > 0, "Second instance must receive requests");
        assertEquals(6, totalCalls());
        System.out.printf("Feign discovery=%s, isolated group=%s, instance requests=%d/%d%n",
                naming == null ? "simple" : "Nacos", GROUP, CALLS[0].get(), CALLS[1].get());
    }

    @Test void remoteFailuresFailClosedWithoutRetryOrLeakingDetails() {
        responseBody = "private-backend-details";
        for (int code : new int[]{404, 403, 500, 503}) {
            status = code;
            int before = totalCalls();
            var e = assertThrows(RealtimeRequestException.class, () -> client.check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111"));
            assertEquals(code == 404 ? RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE
                    : RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE, e.getCode());
            assertFalse(e.getMessage().contains(responseBody));
            assertEquals(before + 1, totalCalls(), "No automatic retry");
        }
    }

    @Test void rejectsMalformedMismatchedAndOversizedSuccessfulResponses() {
        for (String body : List.of("null", "{broken", "{}", GOOD_BODY.replace("\"OK\"", "\"FAIL\""),
                GOOD_BODY.replace("\"documentId\":10", "\"documentId\":11"),
                GOOD_BODY.replace("\"workspaceId\":7", "\"workspaceId\":9"),
                GOOD_BODY.replace("\"EDITOR\"", "\"ROOT\""),
                GOOD_BODY.replace("\"permissionVersion\":20", "\"permissionVersion\":0"), "x".repeat(8193))) {
            responseBody = body;
            assertEquals(RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE,
                    assertThrows(RealtimeRequestException.class, () -> client.check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111")).getCode());
        }
    }

    @Test void doesNotFollowRedirectsOrForwardInternalCredentialToRedirectTarget() {
        status = 302;
        assertEquals(RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(RealtimeRequestException.class, () -> client.check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111")).getCode());
        assertEquals(0, REDIRECT_CALLS.get());
        assertEquals(1, totalCalls());
    }

    @Test void readTimeoutFailsClosedWithoutRetry() {
        delayMillis = 3000;
        long start = System.nanoTime();
        assertEquals(RealtimeErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(RealtimeRequestException.class, () -> client.check(8L, 7L, 10L, "11111111-1111-4111-8111-111111111111")).getCode());
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsed >= 1500 && elapsed < 2900, "Expected configured 2s read timeout, got " + elapsed);
        assertEquals(1, totalCalls());
    }

    static int totalCalls() { return CALLS[0].get() + CALLS[1].get(); }

    @AfterAll static void stopFixtures() throws Exception {
        try {
            for (var server : SERVERS) {
                try {
                    if (naming != null) naming.deregisterInstance("core-service", GROUP, "127.0.0.1", server.getAddress().getPort());
                } finally {
                    server.stop(0);
                }
            }
        } finally {
            if (naming != null) naming.shutDown();
            HTTP_WORKERS.shutdownNow();
        }
    }
}
