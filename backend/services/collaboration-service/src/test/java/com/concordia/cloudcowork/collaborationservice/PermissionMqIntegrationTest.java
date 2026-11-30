package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.config.RocketMqConsumerConfig;
import com.concordia.cloudcowork.collaborationservice.model.enums.PermissionEventType;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import com.concordia.cloudcowork.collaborationservice.service.PermissionInvalidationService;
import com.concordia.cloudcowork.collaborationservice.service.impl.ConnectionRegistryServiceImpl;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentSessionServiceImpl;
import com.concordia.cloudcowork.collaborationservice.service.impl.PermissionInvalidationServiceImpl;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.net.*;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import io.netty.channel.Channel;

import static org.junit.jupiter.api.Assertions.*;

/** 真 RocketMQ + 两个独立 Netty 实例及消费组；core 权限 HTTP 使用受控快照夹具。 */
@EnabledIfEnvironmentVariable(named = "PERMISSION_MQ_TEST_ENDPOINTS", matches = ".+")
class PermissionMqIntegrationTest {
    @Test
    @Timeout(90)
    void bothNodesInvalidateOldConnectionsButKeepNewGrantsAndFenceInFlightJoin() throws Exception {
        var fixture = new RealtimeJoinTest();
        var registryB = new ConnectionRegistryServiceImpl();
        RealtimeServer serverB = null;
        try {
            fixture.start();
            var sessionsB = new DocumentSessionServiceImpl(fixture.accessClient);
            serverB = new RealtimeServer(0, ticket -> WsTicketServiceTest.data(), "http://localhost:5173",
                    sessionsB, new RealtimeMessageCodec(), registryB);
            serverB.start();
            int portB = ((InetSocketAddress)((Channel)ReflectionTestUtils.getField(serverB, "serverChannel")).localAddress()).getPort();
            String topic = System.getenv("PERMISSION_MQ_TEST_TOPIC");
            assertNotNull(topic); assertTrue(topic.startsWith("ccw_permission_test_"));
            var handledA = new ConcurrentHashMap<UUID, AtomicInteger>();
            var handledB = new ConcurrentHashMap<UUID, AtomicInteger>();
            try (var nodeA = consumerContext(fixture, fixture.registry, System.getenv("PERMISSION_MQ_TEST_GROUP_A"), topic, handledA);
                 var nodeB = consumerContext(fixture, registryB, System.getenv("PERMISSION_MQ_TEST_GROUP_B"), topic, handledB);
                 var producer = nodeA.getBean(ClientServiceProvider.class).newProducerBuilder()
                         .setClientConfiguration(nodeA.getBean(ClientConfiguration.class)).setTopics(topic).build()) {
                var firstA = fixture.connect(); var firstB = connectB(fixture, portB);
                firstA.send(fixture.joinMessage("10")); firstA.next(); firstB.send(fixture.joinMessage("10")); firstB.next();
                fixture.role.set("VIEWER"); fixture.permissionVersion.set(21);
                var changed = RealtimeJoinTest.permissionEvent(21);
                sendEvent(fixture, nodeA, producer, topic, changed);
                assertRevoked(firstA); assertRevoked(firstB);
                awaitVersion(fixture.registry, registryB, 21);
                assertEquals(0, fixture.sessions.participantCount(10)); assertEquals(0, sessionsB.participantCount(10));

                var freshA = fixture.connect(); var freshB = connectB(fixture, portB);
                freshA.send(fixture.joinMessage("10")); assertEquals("VIEW", freshA.next().path("data").path("accessMode").asText());
                freshB.send(fixture.joinMessage("10")); freshB.next();
                var older = RealtimeJoinTest.permissionEvent(20);
                sendEvent(fixture, nodeA, producer, topic, older);
                sendEvent(fixture, nodeA, producer, topic, changed); // 同一个业务 eventId 重发。
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((count(handledA, older.getEventId()) < 1 || count(handledB, older.getEventId()) < 1
                        || count(handledA, changed.getEventId()) < 2 || count(handledB, changed.getEventId()) < 2)
                        && System.nanoTime() < deadline) Thread.sleep(10);
                assertTrue(count(handledA, older.getEventId()) >= 1); assertTrue(count(handledB, older.getEventId()) >= 1);
                assertTrue(count(handledA, changed.getEventId()) >= 2); assertTrue(count(handledB, changed.getEventId()) >= 2);
                freshA.command("PING", Map.of()); assertEquals("PONG", freshA.next().path("type").asText());
                freshB.command("PING", Map.of()); assertEquals("PONG", freshB.next().path("type").asText());
                assertFalse(freshA.closed.isDone()); assertFalse(freshB.closed.isDone());

                fixture.status.set(404); fixture.permissionVersion.set(22);
                send(fixture, nodeA, producer, topic, 22, PermissionEventType.WORKSPACE_MEMBER_REMOVED);
                assertRevoked(freshA); assertRevoked(freshB); awaitVersion(fixture.registry, registryB, 22);

                // 模拟重新加入后，又在 JOIN 查询过程中变更权限；旧 23 快照不得入场。
                fixture.status.set(200); fixture.role.set("EDITOR"); fixture.permissionVersion.set(23); fixture.block.set(true);
                var joining = fixture.connect(); joining.send(fixture.joinMessage("10"));
                assertTrue(fixture.blockedEntered.await(2, TimeUnit.SECONDS));
                fixture.role.set("VIEWER"); fixture.permissionVersion.set(24);
                send(fixture, nodeA, producer, topic, 24, PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED);
                awaitVersion(fixture.registry, registryB, 24); fixture.release.countDown();
                assertRevoked(joining); assertEquals(0, fixture.sessions.participantCount(10));
                System.out.println("PERMISSION_MQ_BOTH_NODES_VERIFIED versions=21,22,24 groups="
                        + System.getenv("PERMISSION_MQ_TEST_GROUP_A") + "," + System.getenv("PERMISSION_MQ_TEST_GROUP_B"));
            }
        } finally {
            fixture.release.countDown();
            if (serverB != null) serverB.stop();
            fixture.stop();
        }
    }

    AnnotationConfigApplicationContext consumerContext(RealtimeJoinTest fixture, ConnectionRegistryServiceImpl registry,
            String group, String topic, ConcurrentHashMap<UUID, AtomicInteger> handled) {
        assertNotNull(group); assertTrue(group.startsWith("ccw_permission_test_"));
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("permission-mq", Map.of(
                "app.rocketmq.enabled", "true", "app.rocketmq.endpoints", System.getenv("PERMISSION_MQ_TEST_ENDPOINTS"),
                "app.rocketmq.topic", topic, "app.rocketmq.consumer-group", group, "app.rocketmq.tls-enabled", "false")));
        context.registerBean(ObjectMapper.class, () -> fixture.json);
        var delegate = new PermissionInvalidationServiceImpl(registry);
        context.registerBean(PermissionInvalidationService.class, () -> event -> delegate.invalidate(event)
                .whenComplete((ignored, failure) -> {
                    if (failure == null) handled.computeIfAbsent(event.getEventId(), key -> new AtomicInteger()).incrementAndGet();
                }));
        context.register(RocketMqConsumerConfig.class); context.refresh(); return context;
    }

    int count(ConcurrentHashMap<UUID, AtomicInteger> handled, UUID id) {
        var value = handled.get(id); return value == null ? 0 : value.get();
    }

    RealtimeJoinTest.Connection connectB(RealtimeJoinTest fixture, int port) throws Exception {
        int original = fixture.port;
        try { fixture.port = port; return fixture.connect(); } finally { fixture.port = original; }
    }

    void send(RealtimeJoinTest fixture, AnnotationConfigApplicationContext node, Producer producer,
            String topic, long version, PermissionEventType type) throws Exception {
        var event = RealtimeJoinTest.permissionEvent(version); event.setEventType(type);
        sendEvent(fixture, node, producer, topic, event);
    }
    void sendEvent(RealtimeJoinTest fixture, AnnotationConfigApplicationContext node, Producer producer,
            String topic, com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto event) throws Exception {
        producer.send(node.getBean(ClientServiceProvider.class).newMessageBuilder().setTopic(topic)
                .setTag(event.getEventType().name()).setKeys(event.getEventId().toString())
                .setBody(fixture.json.writeValueAsBytes(event)).build());
    }
    void assertRevoked(RealtimeJoinTest.Connection connection) throws Exception {
        var error = connection.next(); assertEquals("ERROR", error.path("type").asText());
        assertEquals("DOCUMENT_NOT_ACCESSIBLE", error.path("data").path("code").asText());
        assertEquals(4403, connection.closed.get(5, TimeUnit.SECONDS));
    }
    void awaitVersion(ConnectionRegistryServiceImpl a, ConnectionRegistryServiceImpl b, long version) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((a.getChangeVersion(7, 8) < version || b.getChangeVersion(7, 8) < version) && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(version, a.getChangeVersion(7, 8)); assertEquals(version, b.getChangeVersion(7, 8));
    }
}
