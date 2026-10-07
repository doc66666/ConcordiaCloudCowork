package com.concordia.cloudcowork.core.workspace.service.impl;

import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.model.enums.OutboxStatus;
import com.concordia.cloudcowork.core.shared.model.enums.PermissionEventType;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.service.WorkspaceMemberService;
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

import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.*;
import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

/** Real PostgreSQL + MyBatis + Spring transactional proxy. Only isolated fixture IDs are removed. */
@EnabledIfEnvironmentVariable(named = "DOCUMENT_NODE_TEST_JDBC_URL", matches = ".+")
class PermissionOutboxTransactionTest {
    static DriverManagerDataSource dataSource;
    static SqlSessionTemplate sql;
    static JdbcTemplate jdbc;
    long ownerId, editorId, workspaceId;
    PermissionOutboxMapper outbox;
    WorkspaceMemberService service;

    @BeforeAll static void migrate() {
        dataSource = new DriverManagerDataSource(System.getenv("DOCUMENT_NODE_TEST_JDBC_URL"),
                System.getenv("DOCUMENT_NODE_TEST_DB_USER"), System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"));
        var flyway = Flyway.configure().dataSource(dataSource).defaultSchema("core").schemas("core")
                .locations("classpath:db/migration", "classpath:db/local").load();
        flyway.migrate();
        assertEquals(0, flyway.migrate().migrationsExecuted);
        jdbc = new JdbcTemplate(dataSource);
        var configuration = new Configuration(new Environment("outbox-test", new SpringManagedTransactionFactory(), dataSource));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(WorkspaceMapper.class);
        configuration.addMapper(WorkspaceMemberMapper.class);
        configuration.addMapper(PermissionOutboxMapper.class);
        sql = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(configuration));
    }

    @BeforeEach void setup() {
        ownerId = createUser();
        editorId = createUser();
        workspaceId = jdbc.queryForObject("""
                INSERT INTO core.workspace(name, slug, owner_user_id, created_at, updated_at)
                VALUES ('outbox test', ?, ?, now(), now()) RETURNING id
                """, Long.class, "outbox-" + UUID.randomUUID(), ownerId);
        addMember(ownerId, "OWNER");
        addMember(editorId, "EDITOR");
        outbox = sql.getMapper(PermissionOutboxMapper.class);
        service = transactional(outbox);
    }

    @AfterEach void cleanup() {
        if (workspaceId > 0) {
            jdbc.update("DELETE FROM core.permission_event_outbox WHERE workspace_id = ?", workspaceId);
            jdbc.update("DELETE FROM core.workspace_member WHERE workspace_id = ?", workspaceId);
            jdbc.update("DELETE FROM core.workspace WHERE id = ?", workspaceId);
        }
        if (ownerId > 0) jdbc.update("DELETE FROM core.app_user WHERE id = ?", ownerId);
        if (editorId > 0) jdbc.update("DELETE FROM core.app_user WHERE id = ?", editorId);
    }

    @Test void removalCommitsOnePendingEventAndRepeatedRemovalDoesNotDuplicate() {
        assertTrue(service.removeMember(ownerId, workspaceId, editorId));
        assertEquals("LEFT", memberStatus());
        assertEquals(2L, workspaceVersion());
        assertEquals(2L, memberVersion());
        var event = onlyEvent();
        assertEquals(PermissionEventType.WORKSPACE_MEMBER_REMOVED, event.getEventType());
        assertEquals(workspaceId, event.getWorkspaceId());
        assertEquals(editorId, event.getUserId());
        assertEquals(2L, event.getWorkspacePermissionVersion());
        assertEquals(OutboxStatus.PENDING, event.getStatus());
        assertEquals(0, event.getAttempts());
        assertEquals(event.getCreatedAt(), event.getNextAttemptAt());
        assertNull(event.getPublishedAt());
        assertNull(event.getClaimToken());
        assertNull(event.getLockedUntil());
        assertTrue(service.removeMember(ownerId, workspaceId, editorId));
        assertEquals(event.getEventId(), onlyEvent().getEventId());
        assertEquals(2L, workspaceVersion());
    }

    @Test void roleChangeRecordsDatabaseWorkspaceVersionNotMemberVersion() {
        jdbc.update("UPDATE core.workspace SET permission_version = 8 WHERE id = ?", workspaceId);
        service.updateRole(ownerId, workspaceId, editorId, "EDITOR");
        assertEquals(0L, countEvents());
        service.updateRole(ownerId, workspaceId, editorId, "VIEWER");
        var event = onlyEvent();
        assertEquals(PermissionEventType.WORKSPACE_MEMBER_ROLE_CHANGED, event.getEventType());
        assertEquals(9L, event.getWorkspacePermissionVersion());
        assertEquals(2L, memberVersion());
        service.updateRole(ownerId, workspaceId, editorId, "VIEWER");
        assertEquals(1L, countEvents());
    }

    @Test void actualDatabaseInsertFailureRollsBackMembershipAndBothVersions() {
        PermissionOutboxMapper faulty = mock(PermissionOutboxMapper.class, delegatesTo(outbox));
        doAnswer(call -> {
            PermissionOutboxEvent event = call.getArgument(0);
            event.setWorkspacePermissionVersion(0L); // Force a real database CHECK constraint violation.
            return outbox.insert(event);
        }).when(faulty).insert(any());
        assertThrows(DataAccessException.class,
                () -> transactional(faulty).removeMember(ownerId, workspaceId, editorId));
        assertUnchanged();
    }

    @Test void failureAfterSuccessfulInsertRollsBackEventAsWellAsBusinessChange() {
        PermissionOutboxMapper faulty = mock(PermissionOutboxMapper.class, delegatesTo(outbox));
        doAnswer(call -> {
            assertEquals(1, outbox.insert(call.getArgument(0)));
            throw new IllegalStateException("Failure before transaction commit");
        }).when(faulty).insert(any());
        assertThrows(IllegalStateException.class,
                () -> transactional(faulty).updateRole(ownerId, workspaceId, editorId, "VIEWER"));
        assertUnchanged();
        assertEquals("EDITOR", jdbc.queryForObject("SELECT role FROM core.workspace_member WHERE workspace_id=? AND user_id=?",
                String.class, workspaceId, editorId));
    }

    @Test void concurrentRemovalProducesOnlyOneEvent() throws Exception {
        try (var workers = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            Callable<Boolean> action = () -> { start.await(); return service.removeMember(ownerId, workspaceId, editorId); };
            var first = workers.submit(action);
            var second = workers.submit(action);
            start.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertTrue(second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1L, countEvents());
        assertEquals(2L, workspaceVersion());
        assertEquals("LEFT", memberStatus());
    }

    @Test void zeroInsertCountDoesNotSilentlyCommitBusinessChange() {
        var faulty = mock(PermissionOutboxMapper.class);
        when(faulty.insert(any())).thenReturn(0);
        assertThrows(IllegalStateException.class,
                () -> transactional(faulty).removeMember(ownerId, workspaceId, editorId));
        assertUnchanged();
    }

    WorkspaceMemberService transactional(PermissionOutboxMapper mapper) {
        var workspaces = sql.getMapper(WorkspaceMapper.class);
        var members = sql.getMapper(WorkspaceMemberMapper.class);
        var target = new WorkspaceMemberServiceImpl(members, workspaces, Clock.systemUTC(),
                references(null, workspaces, members, null), mapper);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(interceptor);
        return (WorkspaceMemberService) proxy.getProxy();
    }

    long createUser() {
        String email = "outbox-" + UUID.randomUUID() + "@example.test";
        return jdbc.queryForObject("""
                INSERT INTO core.app_user(email, email_normalized, display_name, status, created_at, updated_at)
                VALUES (?, ?, 'outbox test', 'ACTIVE', now(), now()) RETURNING id
                """, Long.class, email, email);
    }
    void addMember(long userId, String role) {
        jdbc.update("""
                INSERT INTO core.workspace_member(workspace_id, user_id, role, created_at, updated_at, joined_at)
                VALUES (?, ?, ?, now(), now(), now())
                """, workspaceId, userId, role);
    }
    PermissionOutboxEvent onlyEvent() {
        assertEquals(1L, countEvents());
        UUID id = jdbc.queryForObject("SELECT event_id FROM core.permission_event_outbox WHERE workspace_id=?", UUID.class, workspaceId);
        return outbox.findById(id);
    }
    long countEvents() { return jdbc.queryForObject("SELECT count(*) FROM core.permission_event_outbox WHERE workspace_id=?", Long.class, workspaceId); }
    long workspaceVersion() { return jdbc.queryForObject("SELECT permission_version FROM core.workspace WHERE id=?", Long.class, workspaceId); }
    long memberVersion() { return jdbc.queryForObject("SELECT permission_version FROM core.workspace_member WHERE workspace_id=? AND user_id=?", Long.class, workspaceId, editorId); }
    String memberStatus() { return jdbc.queryForObject("SELECT status FROM core.workspace_member WHERE workspace_id=? AND user_id=?", String.class, workspaceId, editorId); }
    void assertUnchanged() {
        assertEquals("ACTIVE", memberStatus());
        assertEquals(1L, workspaceVersion());
        assertEquals(1L, memberVersion());
        assertEquals(0L, countEvents());
    }
}
