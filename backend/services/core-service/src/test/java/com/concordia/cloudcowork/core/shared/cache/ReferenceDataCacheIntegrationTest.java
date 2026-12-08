package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.document.model.dto.*;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.impl.DocumentServiceImpl;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.workspace.mapper.*;
import com.concordia.cloudcowork.core.workspace.model.dto.*;
import com.concordia.cloudcowork.core.workspace.model.entity.*;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.service.impl.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

/** 两个真实存储 + 原业务 Service；只创建/清理本测试生成的 fixture，不 FLUSHDB。 */
@EnabledIfEnvironmentVariable(named = "DOCUMENT_NODE_TEST_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "REDIS_LOCK_TEST_ADDRESS", matches = ".+")
class ReferenceDataCacheIntegrationTest {
    static HikariDataSource dataSource;
    static LettuceConnectionFactory factory;
    static StringRedisTemplate redis;
    static JdbcTemplate jdbc;
    static SqlSessionTemplate sql;
    static DataSourceTransactionManager manager;
    TransactionTemplate tx;
    UserMapper users;
    WorkspaceMapper workspaces;
    WorkspaceMemberMapper members;
    DocumentMapper documents;
    ReferenceDataService references;
    LookupBloomFilter bloom;
    WorkSpaceServiceImpl workspaceService;
    WorkspaceMemberServiceImpl memberService;
    WorkspaceInvitationServiceImpl invitationService;
    DocumentServiceImpl documentService;
    long ownerId, editorId, workspaceId;
    String ownerEmail, editorEmail;
    DocumentNode root, document;
    final List<Long> nodeIds = new ArrayList<>();

    @BeforeAll static void connect() {
        var config = new HikariConfig();
        config.setJdbcUrl(System.getenv("DOCUMENT_NODE_TEST_JDBC_URL"));
        config.setUsername(System.getenv("DOCUMENT_NODE_TEST_DB_USER"));
        config.setPassword(System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"));
        config.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).defaultSchema("core").schemas("core")
                .locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        manager = new DataSourceTransactionManager(dataSource);
        var mybatis = new Configuration(new Environment("cache-integration", new SpringManagedTransactionFactory(), dataSource));
        mybatis.setMapUnderscoreToCamelCase(true);
        mybatis.addMapper(UserMapper.class); mybatis.addMapper(WorkspaceMapper.class);
        mybatis.addMapper(WorkspaceMemberMapper.class); mybatis.addMapper(WorkspaceInvitationMapper.class);
        mybatis.addMapper(DocumentMapper.class);
        mybatis.addMapper(PermissionOutboxMapper.class);
        sql = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(mybatis));
        URI uri = URI.create(System.getenv("REDIS_LOCK_TEST_ADDRESS"));
        var redisConfig = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        redisConfig.setDatabase(Integer.parseInt(System.getenv().getOrDefault("REDIS_LOCK_TEST_DATABASE", "0")));
        String password = System.getenv("REDIS_LOCK_TEST_PASSWORD");
        if (password != null && !password.isBlank()) redisConfig.setPassword(password);
        factory = new LettuceConnectionFactory(redisConfig);
        factory.afterPropertiesSet(); factory.start();
        redis = new StringRedisTemplate(factory);
    }

    @BeforeEach void setup() {
        tx = new TransactionTemplate(manager);
        users = mock(UserMapper.class, delegatesTo(sql.getMapper(UserMapper.class)));
        workspaces = mock(WorkspaceMapper.class, delegatesTo(sql.getMapper(WorkspaceMapper.class)));
        members = mock(WorkspaceMemberMapper.class, delegatesTo(sql.getMapper(WorkspaceMemberMapper.class)));
        documents = mock(DocumentMapper.class, delegatesTo(sql.getMapper(DocumentMapper.class)));
        bloom = new LookupBloomFilter(redis,true,"ccw:test:directory:{"+UUID.randomUUID()+"}");
        var cache = new RedisLookupCache(redis, JsonMapper.builder().build(), manager, new LookupCachePolicy(30,10,5,2), bloom);
        var proxy = new org.springframework.aop.aspectj.annotation.AspectJProxyFactory(new LookupDataServiceImpl(users,workspaces,members,documents));
        proxy.addAspect(new LookupCacheAspect(cache));
        references = new ReferenceDataServiceImpl(cache, users, workspaces, members, documents, proxy.getProxy());
        workspaceService = new WorkSpaceServiceImpl(workspaces, Clock.systemUTC(), references, sql.getMapper(com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper.class));
        memberService = new WorkspaceMemberServiceImpl(members, workspaces, Clock.systemUTC(), references,
                sql.getMapper(PermissionOutboxMapper.class));
        invitationService = new WorkspaceInvitationServiceImpl(sql.getMapper(WorkspaceInvitationMapper.class),
                workspaces, Clock.systemUTC(), members, references,
                mock(com.concordia.cloudcowork.core.chat.ChatDeliveryService.class));
        documentService = new DocumentServiceImpl(documents, workspaceService, Clock.systemUTC(), 1000, references);
        ownerEmail = "lookup-owner-" + UUID.randomUUID() + "@example.test";
        editorEmail = "lookup-editor-" + UUID.randomUUID() + "@example.test";
        ownerId = createUser(ownerEmail); editorId = createUser(editorEmail);
        var create = new CreateWorkspaceRequestDto(); create.setName("lookup test");
        Workspace workspace = tx.execute(status -> workspaceService.createWorkspace(ownerId, create));
        workspaceId = workspace.getId();
        WorkspaceMember member = new WorkspaceMember();
        member.setWorkspaceId(workspaceId); member.setUserId(editorId); member.setRole("EDITOR");
        member.setStatus(WorkspaceMemberStatus.ACTIVE); member.setPermissionVersion(1L);
        member.setCreatedAt(Instant.now()); member.setUpdatedAt(member.getCreatedAt()); member.setJoinedAt(member.getCreatedAt());
        workspaces.insertMember(member);
        root = createNode(null, "root", DocumentNodeType.FOLDER);
        document = createNode(root.getId(), "doc", DocumentNodeType.DOCUMENT);
        new LookupBloomWarmup(bloom,jdbc,manager).warm(true);
        assertTrue(bloom.ready());
        clearInvocations(users, workspaces, members, documents);
    }

    @AfterEach void cleanup() {
        // 限定到本测试生成的 workspace/user ID；即使测试曾删除节点也清理其缓存 revision。
        if (workspaceId > 0) {
            jdbc.update("DELETE FROM core.permission_event_outbox WHERE workspace_id = ?", workspaceId);
            jdbc.update("DELETE FROM core.workspace_invitation WHERE workspace_id = ?", workspaceId);
            jdbc.update("DELETE FROM core.document_node WHERE workspace_id = ?", workspaceId);
            jdbc.update("DELETE FROM core.workspace_member WHERE workspace_id = ?", workspaceId);
            jdbc.update("DELETE FROM core.workspace WHERE id = ?", workspaceId);
        }
        if (ownerId > 0) jdbc.update("DELETE FROM core.app_user WHERE id = ?", ownerId);
        if (editorId > 0) jdbc.update("DELETE FROM core.app_user WHERE id = ?", editorId);
        List<String> keys = new ArrayList<>();
        keys.add(LookupCacheKeys.workspace(workspaceId));
        for (long user : new long[]{ownerId, editorId}) {
            keys.add(LookupCacheKeys.user(user)); keys.add(LookupCacheKeys.member(workspaceId, user));
        }
        if (ownerEmail != null) keys.add(LookupCacheKeys.userEmail(ownerEmail));
        if (editorEmail != null) keys.add(LookupCacheKeys.userEmail(editorEmail));
        nodeIds.forEach(id -> keys.add(LookupCacheKeys.document(id)));
        List.copyOf(keys).forEach(key -> keys.add(LookupCacheKeys.revision(key)));
        redis.delete(keys);
        if(bloom!=null)redis.delete(bloom.keys());
    }
    @AfterAll static void disconnect() {
        if (factory != null) factory.destroy();
        if (dataSource != null) dataSource.close();
    }

    @Test void ticketJoinAndWorkspaceQueriesShareEntityCacheAndWarmReadsDoNotHitSql() {
        assertFalse(redis.hasKey(LookupCacheKeys.workspace(workspaceId)), "create must not warm absent cache");
        var ticket = references.findTicketData(editorId, document.getId()).orElseThrow();
        assertEquals("EDITOR", ticket.getRole());
        ticket.setRole("caller mutation");
        for (int i = 0; i < 3; i++) {
            assertEquals("EDITOR", references.findReadableAccess(editorId, workspaceId, document.getId()).orElseThrow().getRole());
            assertEquals("EDITOR", workspaceService.getWorkspace(editorId, workspaceId).getCurrentUserRole());
        }
        verify(users, times(1)).findById(editorId);
        verify(members, times(1)).findByWorkspaceAndUser(workspaceId, editorId);
        verify(workspaces, times(1)).findById(workspaceId);
        verify(documents, times(1)).findByNodeId(document.getId());
        verify(documents, never()).findReadableTicketData(any(), any());
        verify(documents, never()).findReadableDocumentAccess(any(), any(), any());
        assertNull(JsonMapper.builder().build().readValue(redis.opsForValue().get(LookupCacheKeys.workspace(workspaceId)),
                Workspace.class).getCurrentUserRole(), "caller role must not pollute shared workspace cache");
    }

    @Test void roleChangeAndMemberRemovalRefreshPermissionsAndWorkspaceVersion() {
        references.findTicketData(editorId, document.getId()).orElseThrow();
        tx.executeWithoutResult(status -> memberService.updateRole(ownerId, workspaceId, editorId, "VIEWER"));
        var access = references.findReadableAccess(editorId, workspaceId, document.getId()).orElseThrow();
        assertEquals("VIEWER", access.getRole()); assertEquals(2L, access.getPermissionVersion());
        tx.executeWithoutResult(status -> memberService.removeMember(ownerId, workspaceId, editorId));
        assertTrue(references.findReadableAccess(editorId, workspaceId, document.getId()).isEmpty());
        assertEquals(WorkspaceMemberStatus.LEFT, references.findMember(workspaceId, editorId).orElseThrow().getStatus());
    }

    @Test void acceptingInvitationReactivatesCachedLeftMembership() {
        references.findMember(workspaceId, editorId);
        tx.executeWithoutResult(status -> memberService.removeMember(ownerId, workspaceId, editorId));
        assertEquals(WorkspaceMemberStatus.LEFT, references.findMember(workspaceId, editorId).orElseThrow().getStatus());
        WorkspaceInvitation invitation = tx.execute(status -> invitationService.createInvitation(ownerId, workspaceId,
                new CreateInvitationRequestDto(editorEmail, "VIEWER", 1)));
        assertEquals(Boolean.TRUE, tx.execute(status -> invitationService.acceptInvitation(editorId, invitation.getId())));
        var access = references.findReadableAccess(editorId, workspaceId, document.getId()).orElseThrow();
        assertEquals("VIEWER", access.getRole()); assertEquals(3L, access.getPermissionVersion());
    }

    @Test void workspaceUpdateAndArchiveRefreshExistingCache() {
        Workspace workspace = workspaceService.getWorkspace(ownerId, workspaceId);
        var update = new UpdateWorkspaceRequestDto(); update.setName("renamed"); update.setRowVersion(workspace.getRowVersion());
        tx.executeWithoutResult(status -> workspaceService.updateWorkspace(ownerId, workspaceId, update));
        assertEquals("renamed", workspaceService.getWorkspace(ownerId, workspaceId).getName());
        tx.executeWithoutResult(status -> workspaceService.archiveWorkspace(ownerId, workspaceId));
        assertTrue(references.findVisibleWorkspace(workspaceId, ownerId).isEmpty());
        assertTrue(references.findTicketData(ownerId, document.getId()).isEmpty());
    }

    @Test void renameMoveAndDeleteRefreshEveryCachedDescendantWithoutWarmingColdNodes() {
        DocumentNode target = createNode(null, "target", DocumentNodeType.FOLDER);
        DocumentNode cold = createNode(root.getId(), "cold", DocumentNodeType.DOCUMENT);
        references.findDocument(workspaceId, root.getId()); references.findDocument(workspaceId, document.getId());
        tx.executeWithoutResult(status -> documentService.moveNode(ownerId, workspaceId, root.getId(),
                new DocumentMoveDto(target.getId(), 0L)));
        DocumentNode moved = references.findDocument(workspaceId, document.getId()).orElseThrow();
        assertEquals(target.getPath() + ".n" + root.getId() + ".n" + document.getId(), moved.getPath());
        assertEquals(1L, moved.getRowVersion());
        assertFalse(redis.hasKey(LookupCacheKeys.document(cold.getId())));
        tx.executeWithoutResult(status -> documentService.renameNode(ownerId, workspaceId, document.getId(),
                new DocumentRenameDto("renamed", 1L)));
        assertEquals("renamed", references.findDocument(workspaceId, document.getId()).orElseThrow().getName());
        tx.executeWithoutResult(status -> documentService.deleteNode(ownerId, workspaceId, root.getId(), 1L));
        assertFalse(redis.hasKey(LookupCacheKeys.document(root.getId())));
        assertFalse(redis.hasKey(LookupCacheKeys.document(document.getId())));
        assertTrue(references.findTicketData(editorId, document.getId()).isEmpty());
        assertTrue(references.findDocument(workspaceId, target.getId()).isPresent());
    }

    @Test void realTransactionRollbackKeepsDatabaseAndCacheUnchanged() {
        references.findTicketData(editorId, document.getId()).orElseThrow();
        String oldMember = redis.opsForValue().get(LookupCacheKeys.member(workspaceId, editorId));
        String oldNode = redis.opsForValue().get(LookupCacheKeys.document(document.getId()));
        tx.executeWithoutResult(status -> {
            memberService.updateRole(ownerId, workspaceId, editorId, "VIEWER");
            documentService.renameNode(ownerId, workspaceId, document.getId(), new DocumentRenameDto("rolled back", 0L));
            assertEquals(oldMember, redis.opsForValue().get(LookupCacheKeys.member(workspaceId, editorId)));
            status.setRollbackOnly();
        });
        assertEquals(oldMember, redis.opsForValue().get(LookupCacheKeys.member(workspaceId, editorId)));
        assertEquals(oldNode, redis.opsForValue().get(LookupCacheKeys.document(document.getId())));
        assertEquals("EDITOR", members.findByWorkspaceAndUser(workspaceId, editorId).orElseThrow().getRole());
        assertEquals("doc", documents.findByNodeId(document.getId()).orElseThrow().getName());
    }

    @Test void writeAuthorizationBypassesStaleCacheAndUserStatusChangeIsReflectedAfterRefresh() {
        references.findTicketData(editorId, document.getId()).orElseThrow();
        // 模拟越过业务层的数据库修改，故意不发缓存同步，以验证写操作不信任旧授权。
        jdbc.update("UPDATE core.workspace_member SET status = 'LEFT' WHERE workspace_id = ? AND user_id = ?", workspaceId, editorId);
        assertThrows(WorkspaceNotFoundException.class,
                () -> tx.execute(status -> workspaceService.requireEditableWorkspace(editorId, workspaceId)));
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE core.app_user SET status = 'DISABLED' WHERE id = ?", editorId);
            references.userChanged(editorId, editorEmail);
        });
        assertTrue(references.findReadableAccess(editorId, workspaceId, document.getId()).isEmpty());
        assertEquals(UserStatus.DISABLED, users.findById(editorId).orElseThrow().getStatus());
    }

    @Test void inaccessibleWorkspaceAndFolderNeverProduceDocumentAccess() {
        assertTrue(references.findReadableAccess(editorId, workspaceId, root.getId()).isEmpty());
        assertTrue(references.findDocument(workspaceId + 10000000, document.getId()).isEmpty());
        assertTrue(references.findReadableAccess(Long.MAX_VALUE, workspaceId, document.getId()).isEmpty());
        assertTrue(references.findDocument(workspaceId, Long.MAX_VALUE).isEmpty());
        assertFalse(redis.hasKey(LookupCacheKeys.document(Long.MAX_VALUE)));
    }

    @Test void previouslyMissingEmailBecomesVisibleImmediatelyAfterRegistration() {
        String email="new-"+UUID.randomUUID()+"@example.test";String key=LookupCacheKeys.userEmail(email);
        bloom.add(List.of(key)); // 回滚/删除留下的 bit，模拟误判后产生空值缓存。
        assertTrue(references.findUserByEmail(email).isEmpty());assertEquals("null",redis.opsForValue().get(key));
        long id=tx.execute(status->{long user=createUser(email);references.userChanged(user,email);return user;});
        try {
            assertEquals(id,references.findUserByEmail(email).orElseThrow().getId());
            assertFalse(bloom.definitelyAbsent(LookupCacheKeys.user(id)));
        } finally {jdbc.update("DELETE FROM core.app_user WHERE id=?",id);redis.delete(List.of(key,LookupCacheKeys.revision(key),LookupCacheKeys.user(id),LookupCacheKeys.revision(LookupCacheKeys.user(id))));}
    }

    @Test void failedBloomRegistrationRollsBackSqlInsteadOfHidingCommittedData() {
        var offline=mock(StringRedisTemplate.class);
        doThrow(new org.springframework.data.redis.RedisConnectionFailureException("fixture offline"))
                .when(offline).execute(any(org.springframework.data.redis.core.script.RedisScript.class),anyList(),any(Object[].class));
        var unavailable=new LookupBloomFilter(offline,true,"test");
        var failing=new RedisLookupCache(redis,JsonMapper.builder().build(),manager,new LookupCachePolicy(30,10,5,2),unavailable);
        String before=jdbc.queryForObject("SELECT name FROM core.workspace WHERE id=?",String.class,workspaceId);
        assertThrows(org.springframework.data.redis.RedisConnectionFailureException.class,()->tx.executeWithoutResult(status->{
            jdbc.update("UPDATE core.workspace SET name='must rollback' WHERE id=?",workspaceId);
            failing.refreshAfterCommit(LookupCacheKeys.workspace(workspaceId),Optional::empty);
        }));
        assertEquals(before,jdbc.queryForObject("SELECT name FROM core.workspace WHERE id=?",String.class,workspaceId));
    }

    @Test void rebuildWaitsForAnInFlightInsertAndIncludesItsCommittedIdentity() throws Exception {
        var inserted=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        String email="warming-"+UUID.randomUUID()+"@example.test";
        try(var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
            var write=workers.submit(()->tx.execute(status->{long id=createUser(email);inserted.countDown();
                try{assertTrue(release.await(5,java.util.concurrent.TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}return id;}));
            assertTrue(inserted.await(5,java.util.concurrent.TimeUnit.SECONDS));
            redis.delete(bloom.keys());
            var warm=workers.submit(()->new LookupBloomWarmup(bloom,jdbc,manager).warm(true));
            release.countDown();long id=write.get(8,java.util.concurrent.TimeUnit.SECONDS);warm.get(15,java.util.concurrent.TimeUnit.SECONDS);
            try{assertTrue(bloom.ready());assertFalse(bloom.definitelyAbsent(LookupCacheKeys.user(id)));assertFalse(bloom.definitelyAbsent(LookupCacheKeys.userEmail(email)));}
            finally{jdbc.update("DELETE FROM core.app_user WHERE id=?",id);}
        }finally{release.countDown();}
    }

    private long createUser(String email) {
        return jdbc.queryForObject("""
                INSERT INTO core.app_user(email, email_normalized, display_name, status, created_at, updated_at)
                VALUES (?, ?, 'cache test', 'ACTIVE', now(), now()) RETURNING id
                """, Long.class, email, email);
    }
    private DocumentNode createNode(Long parentId, String name, DocumentNodeType type) {
        DocumentNode node = tx.execute(status -> documentService.createNode(ownerId, workspaceId, new DocumentCreateDto(parentId, name, type)));
        nodeIds.add(node.getId()); return node;
    }
}
