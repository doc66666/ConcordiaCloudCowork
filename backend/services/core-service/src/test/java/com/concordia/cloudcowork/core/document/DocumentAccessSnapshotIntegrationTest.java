package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.service.impl.DocumentAccessServiceImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 实际 JOIN 准入 Service + PostgreSQL：角色和版本必须来自同一条 SQL 的快照。 */
@EnabledIfEnvironmentVariable(named = "DOCUMENT_NODE_TEST_JDBC_URL", matches = ".+")
class DocumentAccessSnapshotIntegrationTest {
    static JdbcTemplate jdbc;
    static DocumentAccessServiceImpl access;
    static DataSourceTransactionManager manager;
    long ownerId, userId, workspaceId, documentId;

    @BeforeAll static void connect() {
        var ds = new DriverManagerDataSource(System.getenv("DOCUMENT_NODE_TEST_JDBC_URL"),
                System.getenv("DOCUMENT_NODE_TEST_DB_USER"), System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(ds).defaultSchema("core").schemas("core")
                .locations("classpath:db/migration", "classpath:db/local").load().migrate();
        jdbc = new JdbcTemplate(ds); manager = new DataSourceTransactionManager(ds);
        var configuration = new Configuration(new Environment("access-snapshot", new SpringManagedTransactionFactory(), ds));
        configuration.setMapUnderscoreToCamelCase(true); configuration.addMapper(DocumentMapper.class);
        access = new DocumentAccessServiceImpl(new SqlSessionTemplate(new SqlSessionFactoryBuilder()
                .build(configuration)).getMapper(DocumentMapper.class));
    }

    @BeforeEach void setup() {
        ownerId = user(); userId = user();
        workspaceId = jdbc.queryForObject("""
                INSERT INTO core.workspace(name, slug, owner_user_id, created_at, updated_at)
                VALUES ('access fixture', ?, ?, now(), now()) RETURNING id
                """, Long.class, "access-" + UUID.randomUUID(), ownerId);
        jdbc.update("""
                INSERT INTO core.workspace_member(workspace_id,user_id,role,created_at,updated_at)
                VALUES (?,?,'EDITOR',now(),now())
                """, workspaceId, userId);
        documentId = jdbc.queryForObject("SELECT nextval(pg_get_serial_sequence('core.document_node','id'))", Long.class);
        jdbc.update("""
                INSERT INTO core.document_node(id,workspace_id,name,type,path,created_by,created_at,updated_at)
                VALUES (?,?,'access fixture','DOCUMENT',CAST(? AS public.ltree),?,now(),now())
                """, documentId, workspaceId, "w" + workspaceId + ".n" + documentId, ownerId);
    }

    @AfterEach void cleanup() {
        if (documentId > 0) jdbc.update("DELETE FROM core.document_node WHERE id=?", documentId);
        if (workspaceId > 0) {
            jdbc.update("DELETE FROM core.workspace_member WHERE workspace_id=?", workspaceId);
            jdbc.update("DELETE FROM core.workspace WHERE id=?", workspaceId);
        }
        if (ownerId > 0) jdbc.update("DELETE FROM core.app_user WHERE id=?", ownerId);
        if (userId > 0) jdbc.update("DELETE FROM core.app_user WHERE id=?", userId);
    }

    @Test void readsConsistentRoleAndVersionBeforeAndAfterCommit() throws Exception {
        try (var worker = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                jdbc.update("UPDATE core.workspace_member SET role='VIEWER' WHERE workspace_id=? AND user_id=?", workspaceId, userId);
                jdbc.update("UPDATE core.workspace SET permission_version=2 WHERE id=?", workspaceId);
                try {
                    var before = worker.submit(() -> access.findReadableAccess(userId, workspaceId, documentId)).get(3, TimeUnit.SECONDS);
                    assertEquals("EDITOR", before.getRole()); assertEquals(1L, before.getPermissionVersion());
                } catch (Exception e) { throw new AssertionError(e); }
            });
        }
        var after = access.findReadableAccess(userId, workspaceId, documentId);
        assertEquals("VIEWER", after.getRole()); assertEquals(2L, after.getPermissionVersion());
    }

    @Test void membershipRemovalIsVisibleImmediatelyWithoutCacheTtl() {
        access.findReadableAccess(userId, workspaceId, documentId);
        jdbc.update("UPDATE core.workspace_member SET status='LEFT' WHERE workspace_id=? AND user_id=?", workspaceId, userId);
        assertThrows(DocumentNotFoundException.class, () -> access.findReadableAccess(userId, workspaceId, documentId));
    }

    @Test void archivedSpaceAndDisabledAccountFailClosed() {
        jdbc.update("UPDATE core.workspace SET status='ARCHIVED' WHERE id=?", workspaceId);
        assertThrows(DocumentNotFoundException.class, () -> access.findReadableAccess(userId, workspaceId, documentId));
        jdbc.update("UPDATE core.workspace SET status='ACTIVE' WHERE id=?", workspaceId);
        jdbc.update("UPDATE core.app_user SET status='DISABLED' WHERE id=?", userId);
        assertThrows(DocumentNotFoundException.class, () -> access.findReadableAccess(userId, workspaceId, documentId));
    }

    @Test void crossWorkspaceFolderAndDeletedDocumentAreNotAccessible() {
        assertThrows(DocumentNotFoundException.class, () -> access.findReadableAccess(userId, workspaceId + 1000000, documentId));
        jdbc.update("UPDATE core.document_node SET type='FOLDER' WHERE id=?", documentId);
        assertThrows(DocumentNotFoundException.class, () -> access.findReadableAccess(userId, workspaceId, documentId));
        jdbc.update("DELETE FROM core.document_node WHERE id=?", documentId);
        assertThrows(DocumentNotFoundException.class, () -> access.findReadableAccess(userId, workspaceId, documentId));
    }

    long user() {
        String email = "access-" + UUID.randomUUID() + "@example.test";
        return jdbc.queryForObject("""
                INSERT INTO core.app_user(email,email_normalized,display_name,status,created_at,updated_at)
                VALUES (?,?,'access fixture','ACTIVE',now(),now()) RETURNING id
                """, Long.class, email, email);
    }
}
