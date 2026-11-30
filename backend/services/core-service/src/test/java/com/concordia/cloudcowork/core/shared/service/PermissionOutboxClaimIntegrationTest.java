package com.concordia.cloudcowork.core.shared.service;

import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.OutboxStatus;
import com.concordia.cloudcowork.core.shared.service.impl.PermissionOutboxServiceImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 批量领取会选择全表候选，所以只允许显式指定的隔离测试库，绝不使用本机业务库。 */
@EnabledIfEnvironmentVariable(named = "OUTBOX_CLAIM_TEST_JDBC_URL", matches = ".+")
class PermissionOutboxClaimIntegrationTest {
    static JdbcTemplate jdbc;
    static PermissionOutboxMapper mapper;
    static DataSourceTransactionManager manager;
    static PermissionOutboxService service;
    final List<UUID> fixtureIds = new ArrayList<>();

    @BeforeAll static void connect() {
        String url = System.getenv("OUTBOX_CLAIM_TEST_JDBC_URL");
        assertTrue(url.matches("jdbc:postgresql://[^/]+/ccw_outbox_test_[a-f0-9]{32}"),
                "Use a dedicated ccw_outbox_test_<32 hex> database");
        var dataSource = new DriverManagerDataSource(url,
                System.getenv("DOCUMENT_NODE_TEST_DB_USER"), System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(dataSource).defaultSchema("core").schemas("core")
                .locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM core.permission_event_outbox", Long.class));
        manager = new DataSourceTransactionManager(dataSource);
        var configuration = new Configuration(new Environment("outbox-claim", new SpringManagedTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(PermissionOutboxMapper.class);
        var sql = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(configuration));
        mapper = sql.getMapper(PermissionOutboxMapper.class);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(new PermissionOutboxServiceImpl(mapper, 30));
        proxy.addAdvice(interceptor);
        service = (PermissionOutboxService) proxy.getProxy();
    }

    @AfterEach void cleanup() {
        for (UUID id : fixtureIds) jdbc.update("DELETE FROM core.permission_event_outbox WHERE event_id=?", id);
    }

    @Test void deletionSubjectSurvivesInsertClaimAndReload() {
        var event = new PermissionOutboxEvent();
        event.setEventId(UUID.randomUUID()); fixtureIds.add(event.getEventId());
        event.setEventType(com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType.DOCUMENT_DELETED);
        event.setWorkspaceId(1L); event.setDocumentId(998877L);
        event.setCreatedAt(java.time.Instant.now()); event.setNextAttemptAt(event.getCreatedAt());
        assertEquals(1, mapper.insert(event));
        var claimed = service.claimBatch(2);
        assertEquals(1, claimed.size());
        assertEquals(998877L, claimed.getFirst().getDocumentId());
        assertNull(claimed.getFirst().getUserId()); assertNull(claimed.getFirst().getWorkspacePermissionVersion());
        assertEquals(event.getEventId(), claimed.getFirst().getEventId());
        assertEquals(998877L, mapper.findById(event.getEventId()).getDocumentId());
    }

    @Test void batchReturnsNewValuesAndCommitsWithoutPerRowReloads() {
        UUID first = insert(1), second = insert(2), third = insert(3);
        var before = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class).toInstant();
        var claimed = service.claimBatch(2);
        var after = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class).toInstant();
        assertEquals(Set.of(first, second), ids(claimed));
        assertEquals(2, claimed.stream().map(PermissionOutboxEvent::getClaimToken).distinct().count());
        for (var event : claimed) {
            assertEquals(OutboxStatus.PROCESSING, event.getStatus());
            assertEquals(1, event.getAttempts());
            assertNotNull(event.getClaimToken());
            assertNull(event.getPublishedAt());
            assertEquals(1L, event.getWorkspaceId());
            assertEquals(1L, event.getUserId());
            assertTrue(!event.getLockedUntil().isBefore(before.plusSeconds(30).minusMillis(1)));
            assertTrue(!event.getLockedUntil().isAfter(after.plusSeconds(30).plusMillis(1)));
            // 独立连接读取，验证 Service 返回时事务已提交，RETURNING 与真实数据一致。
            assertEquals(event.getClaimToken(), mapper.findById(event.getEventId()).getClaimToken());
            assertEquals(event.getLockedUntil(), mapper.findById(event.getEventId()).getLockedUntil());
        }
        assertEquals(OutboxStatus.PENDING, mapper.findById(third).getStatus());
        assertEquals(Set.of(third), ids(service.claimBatch(2)));
        assertTrue(service.claimBatch(2).isEmpty());
    }

    @Test void filtersFutureAndPublishedAndReclaimsExpiredLeaseWithNewToken() {
        UUID future = insert(1), published = insert(2), expired = insert(3), active = insert(4);
        jdbc.update("UPDATE core.permission_event_outbox SET next_attempt_at=now()+INTERVAL '1 hour' WHERE event_id=?", future);
        jdbc.update("UPDATE core.permission_event_outbox SET status='PUBLISHED', published_at=now() WHERE event_id=?", published);
        UUID oldToken = UUID.randomUUID();
        jdbc.update("""
                UPDATE core.permission_event_outbox SET status='PROCESSING', claim_token=?,
                    locked_until=now()-INTERVAL '1 second', attempts=1 WHERE event_id=?
                """, oldToken, expired);
        jdbc.update("""
                UPDATE core.permission_event_outbox SET status='PROCESSING', claim_token=?,
                    locked_until=now()+INTERVAL '1 hour', attempts=1 WHERE event_id=?
                """, UUID.randomUUID(), active);
        var claimed = service.claimBatch(100);
        assertEquals(Set.of(expired), ids(claimed));
        assertNotEquals(oldToken, claimed.getFirst().getClaimToken());
        assertEquals(2, claimed.getFirst().getAttempts());
        assertEquals(OutboxStatus.PENDING, mapper.findById(future).getStatus());
        assertEquals(OutboxStatus.PUBLISHED, mapper.findById(published).getStatus());
        assertEquals(1, mapper.findById(active).getAttempts());
    }

    @Test void twoConnectionsSkipLockedRowsAndClaimDisjointBatches() throws Exception {
        Set<UUID> all = Set.of(insert(1), insert(2), insert(3), insert(4));
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> new TransactionTemplate(manager).execute(status -> {
                var batch = service.claimBatch(2);
                locked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test release timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return batch;
            }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                // 第一批事务仍未提交，第二连接必须跳过它，而不是等待它释放锁。
                var second = workers.submit(() -> service.claimBatch(2)).get(3, TimeUnit.SECONDS);
                assertEquals(2, second.size());
                release.countDown();
                var firstBatch = first.get(5, TimeUnit.SECONDS);
                assertEquals(2, firstBatch.size());
                assertTrue(Collections.disjoint(ids(firstBatch), ids(second)));
                var combined = new HashSet<>(ids(firstBatch));
                combined.addAll(ids(second));
                assertEquals(all, combined);
            } finally {
                release.countDown();
            }
        }
    }

    @Test void rollbackRestoresWholeBatchAndRepeatedCallsDoNotReuseCachedResult() {
        UUID first = insert(1), second = insert(2);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            // 先制造一级缓存中的旧实体，领取后应该被清理。
            assertEquals(OutboxStatus.PENDING, mapper.findById(first).getStatus());
            var batch = service.claimBatch(2);
            assertEquals(2, batch.size());
            assertEquals(OutboxStatus.PROCESSING, mapper.findById(first).getStatus());
            assertTrue(service.claimBatch(2).isEmpty());
            var deadline = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP + INTERVAL '30 seconds'", OffsetDateTime.class).toInstant();
            assertTrue(Math.abs(Duration.between(deadline, batch.getFirst().getLockedUntil()).toMillis()) <= 1);
            status.setRollbackOnly();
        });
        for (UUID id : List.of(first, second)) {
            var event = mapper.findById(id);
            assertEquals(OutboxStatus.PENDING, event.getStatus());
            assertNull(event.getClaimToken());
            assertNull(event.getLockedUntil());
            assertEquals(0, event.getAttempts());
        }
    }

    @Test void databaseErrorDoesNotLeavePartOfBatchClaimed() {
        UUID first = insert(1), second = insert(2);
        jdbc.update("UPDATE core.permission_event_outbox SET attempts=2147483647 WHERE event_id=?", second);
        assertThrows(DataAccessException.class, () -> service.claimBatch(2));
        assertEquals(OutboxStatus.PENDING, mapper.findById(first).getStatus());
        assertEquals(OutboxStatus.PENDING, mapper.findById(second).getStatus());
        assertNull(mapper.findById(first).getClaimToken());
        assertEquals(0, mapper.findById(first).getAttempts());
    }

    @Test void publishConfirmationRejectsOldClaimAndIsIdempotent() {
        UUID id = insert(1);
        var old = service.claimBatch(1).getFirst();
        jdbc.update("UPDATE core.permission_event_outbox SET locked_until=now()-INTERVAL '1 second' WHERE event_id=?", id);
        var current = service.claimBatch(1).getFirst();
        assertFalse(service.markPublished(id, old.getClaimToken()));
        assertFalse(service.scheduleRetry(id, old.getClaimToken(), 5));
        assertTrue(service.markPublished(id, current.getClaimToken()));
        assertFalse(service.markPublished(id, current.getClaimToken()));
        var published = mapper.findById(id);
        assertEquals(OutboxStatus.PUBLISHED, published.getStatus()); assertNotNull(published.getPublishedAt());
        assertNull(published.getClaimToken()); assertNull(published.getLockedUntil());
        assertTrue(service.claimBatch(100).isEmpty());
    }

    @Test void retryDelayDoesNotIncrementAttemptUntilNextClaim() {
        UUID id = insert(1); var claimed = service.claimBatch(1).getFirst();
        assertTrue(service.scheduleRetry(id, claimed.getClaimToken(), 5));
        var pending = mapper.findById(id);
        assertEquals(OutboxStatus.PENDING, pending.getStatus()); assertEquals(1, pending.getAttempts());
        assertNull(pending.getClaimToken()); assertNull(pending.getLockedUntil());
        assertTrue(service.claimBatch(1).isEmpty());
        assertFalse(service.markPublished(id, claimed.getClaimToken()));
        jdbc.update("UPDATE core.permission_event_outbox SET next_attempt_at=now()-INTERVAL '1 second' WHERE event_id=?", id);
        var next = service.claimBatch(1).getFirst();
        assertEquals(2, next.getAttempts()); assertNotEquals(claimed.getClaimToken(), next.getClaimToken());
        assertThrows(IllegalArgumentException.class, () -> service.scheduleRetry(id, next.getClaimToken(), 0));
    }

    UUID insert(int version) {
        UUID id = UUID.randomUUID();
        fixtureIds.add(id);
        jdbc.update("""
                INSERT INTO core.permission_event_outbox(event_id, event_type, workspace_id, user_id,
                    workspace_permission_version, created_at, next_attempt_at)
                VALUES (?, 'WORKSPACE_MEMBER_REMOVED', 1, 1, ?,
                    TIMESTAMPTZ '2020-01-01 00:00:00Z' + (? * INTERVAL '1 second'), now()-INTERVAL '1 second')
                """, id, version, version);
        return id;
    }

    static Set<UUID> ids(List<PermissionOutboxEvent> events) {
        return events.stream().map(PermissionOutboxEvent::getEventId).collect(Collectors.toSet());
    }
}
