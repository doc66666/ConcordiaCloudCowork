package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceInvitationMapper;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceInvitationStatus;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Dedicated database only. Tests actual migrations, MyBatis UUID mapping, leases and HTTP retries. */
@EnabledIfEnvironmentVariable(named = "CHAT_TEST_JDBC_URL", matches = ".*/concordia_chat_test")
class ChatSqlIntegrationTest {
    @Test void migrationLeaseRetryAndDecline() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(System.getenv("CHAT_TEST_JDBC_URL"));
        config.setUsername(System.getenv("CHAT_TEST_DB_USER"));
        config.setPassword(System.getenv("CHAT_TEST_DB_PASSWORD"));
        config.setMaximumPoolSize(2);
        try (var ds = new HikariDataSource(config)) {
            Flyway.configure().dataSource(ds).defaultSchema("core").schemas("core")
                    .locations("classpath:db/migration").load().migrate();
            var configuration = new Configuration(new Environment("chat-test", new SpringManagedTransactionFactory(), ds));
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.addMapper(ChatDeliveryMapper.class);
            configuration.addMapper(WorkspaceInvitationMapper.class);
            var sql = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(configuration));
            var mapper = sql.getMapper(ChatDeliveryMapper.class);
            var invitations = sql.getMapper(WorkspaceInvitationMapper.class);
            var jdbc = new JdbcTemplate(ds);
            var transaction = new TransactionTemplate(new DataSourceTransactionManager(ds));
            UUID eventId = UUID.randomUUID();
            transaction.execute(status -> {
                assertEquals(1, mapper.insert(eventId, "{}"));
                var token = UUID.randomUUID();
                var event = mapper.claim(token).stream().filter(e -> e.getEventId().equals(eventId)).findFirst().orElseThrow();
                assertEquals(token, event.getClaimToken()); assertEquals(1, event.getAttempts());
                assertTrue(mapper.claim(UUID.randomUUID()).isEmpty());
                event.setClaimToken(UUID.randomUUID()); assertEquals(0, mapper.delivered(event));
                event.setClaimToken(token); assertEquals(1, mapper.retry(event, "test"));
                jdbc.update("UPDATE core.chat_delivery SET next_attempt_at=now(),attempts=11 WHERE event_id=?", eventId);
                var last = mapper.claim(UUID.randomUUID()).getFirst();
                assertEquals(12, last.getAttempts()); mapper.retry(last, "test");
                assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM core.chat_delivery WHERE event_id=?", String.class, eventId));
                status.setRollbackOnly(); return null;
            });
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM core.chat_delivery WHERE event_id=?", Integer.class, eventId));

            transaction.execute(status -> {
                String email = UUID.randomUUID() + "@chat.test";
                long user = jdbc.queryForObject("INSERT INTO core.app_user(email,email_normalized,display_name,status,created_at,updated_at) VALUES(?,?,'test','ACTIVE',now(),now()) RETURNING id", Long.class, email, email);
                long workspace = jdbc.queryForObject("INSERT INTO core.workspace(name,slug,owner_user_id,status,created_at,updated_at) VALUES('test',?,?,'ACTIVE',now(),now()) RETURNING id", Long.class, UUID.randomUUID().toString(), user);
                UUID id = UUID.randomUUID();
                jdbc.update("INSERT INTO core.workspace_invitation(id,workspace_id,invitee_user_id,role,status,invited_by,expires_at,created_at,updated_at) VALUES(?,?,?,'EDITOR','PENDING',?,now()+interval '1 hour',now(),now())", id, workspace, user, user);
                assertEquals(0, invitations.declinePending(id, user + 100, Instant.now()));
                assertEquals(1, invitations.declinePending(id, user, Instant.now()));
                assertEquals(WorkspaceInvitationStatus.DECLINED, invitations.findByInvitationId(id).orElseThrow().getStatus());
                assertEquals(0, invitations.acceptPending(id, user, Instant.now()));
                status.setRollbackOnly(); return null;
            });

            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var requests = new AtomicInteger();
            String token = "test-chat-token-at-least-32-characters";
            server.createContext("/internal/v1/events", exchange -> {
                assertEquals(token, exchange.getRequestHeaders().getFirst("X-Internal-Chat-Token"));
                exchange.getRequestBody().readAllBytes();
                byte[] response = "{\"code\":\"OK\",\"data\":{\"accepted\":true}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(requests.incrementAndGet() == 1 ? 503 : 200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
            try {
                mapper.insert(eventId, "{}");
                var dispatcher = new ChatDeliveryDispatcher(mapper, "http://127.0.0.1:" + server.getAddress().getPort(), token);
                dispatcher.dispatch();
                assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM core.chat_delivery WHERE event_id=?", String.class, eventId));
                jdbc.update("UPDATE core.chat_delivery SET next_attempt_at=now() WHERE event_id=?", eventId);
                dispatcher.dispatch();
                assertEquals("DELIVERED", jdbc.queryForObject("SELECT status FROM core.chat_delivery WHERE event_id=?", String.class, eventId));
                assertEquals(2, requests.get());
            } finally {
                server.stop(0);
                jdbc.update("DELETE FROM core.chat_delivery WHERE event_id=?", eventId);
            }
        }
    }
}
