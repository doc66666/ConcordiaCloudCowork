package com.concordia.cloudcowork.core.document;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.document.exception.DocumentAlreadyExistedException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFolderException;
import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentVersionConflictException;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentRenameDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentMoveDto;
import com.concordia.cloudcowork.core.document.exception.DocumentMoveInvalidTargetException;
import com.concordia.cloudcowork.core.document.exception.DocumentDeleteLimitExceededException;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.impl.DocumentServiceImpl;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.service.impl.WorkSpaceServiceImpl;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.managed.ManagedTransactionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

/**
 * Opt-in real PostgreSQL checks. Applies Flyway migrations to the selected development database;
 * Test fixtures are rolled back, except the Spring transaction test which commits its
 * isolated fixtures and deletes only those fixture IDs in finally. Sequence gaps are normal.
 * Set DOCUMENT_NODE_TEST_JDBC_URL, DOCUMENT_NODE_TEST_DB_USER and DOCUMENT_NODE_TEST_DB_PASSWORD.
 */
@EnabledIfEnvironmentVariable(named = "DOCUMENT_NODE_TEST_JDBC_URL", matches = ".+")
class DocumentNodeSchemaTest {
    private Connection connection;
    private long userId;
    private long workspaceId;
    private long otherWorkspaceId;
    private long rootId;
    private long folderId;
    private long documentId;
    private long secondRootId;
    private String rootPath;

    @BeforeAll
    static void migrate() {
        Flyway flyway = Flyway.configure()
                .dataSource(System.getenv("DOCUMENT_NODE_TEST_JDBC_URL"),
                        System.getenv("DOCUMENT_NODE_TEST_DB_USER"),
                        System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"))
                .defaultSchema("core").schemas("core")
                .locations("classpath:db/migration", "classpath:db/local")
                .load();
        flyway.migrate();
        assertEquals(0, flyway.migrate().migrationsExecuted, "Repeated migration must be a no-op");
    }

    @BeforeEach
    void setUp() throws SQLException {
        connection = DriverManager.getConnection(System.getenv("DOCUMENT_NODE_TEST_JDBC_URL"),
                System.getenv("DOCUMENT_NODE_TEST_DB_USER"),
                System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"));
        connection.setAutoCommit(false);
        String email = "node-schema-" + UUID.randomUUID() + "@example.test";
        userId = scalar("""
                INSERT INTO core.app_user(email, email_normalized, display_name, status, created_at, updated_at)
                VALUES (?, ?, 'schema test', 'ACTIVE', now(), now()) RETURNING id
                """, email, email);
        workspaceId = createWorkspace();
        otherWorkspaceId = createWorkspace();
        rootId = nextId();
        rootPath = "w" + workspaceId + ".n" + rootId;
        insertNode(rootId, workspaceId, null, "root", "FOLDER", rootPath);
        folderId = nextId();
        insertNode(folderId, workspaceId, rootId, "folder", "FOLDER", rootPath + ".n" + folderId);
        documentId = nextId();
        insertNode(documentId, workspaceId, folderId, "document", "DOCUMENT",
                rootPath + ".n" + folderId + ".n" + documentId);
        secondRootId = nextId();
        insertNode(secondRootId, workspaceId, null, "second", "FOLDER", "w" + workspaceId + ".n" + secondRootId);
    }

    @AfterEach
    void rollBack() throws SQLException {
        if (connection != null) {
            try {
                connection.rollback();
            } finally {
                connection.close();
            }
        }
    }

    @Test
    void ticketQueryMapsServerPermissionAndRejectsInactiveOrUnrelatedUsers() throws SQLException {
        addEditorMembership();
        execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
        execute("UPDATE core.workspace SET permission_version = 9 WHERE id = ?", workspaceId);
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            var data = mapper.findReadableTicketData(userId, documentId).orElseThrow();
            assertEquals(userId, data.getUserId());
            assertEquals(workspaceId, data.getWorkspaceId());
            assertEquals(documentId, data.getDocumentId());
            assertEquals(DocumentNodeType.DOCUMENT, data.getNodeType());
            assertEquals("VIEWER", data.getRole());
            assertEquals(9L, data.getPermissionVersion());
            assertEquals(true, mapper.findReadableTicketData(Long.MAX_VALUE, documentId).isEmpty());
            assertEquals(true, mapper.findReadableTicketData(userId, Long.MAX_VALUE).isEmpty());
            assertEquals(DocumentNodeType.FOLDER, mapper.findReadableTicketData(userId, folderId).orElseThrow().getNodeType());

            execute("UPDATE core.workspace_member SET status = 'LEFT' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertEquals(true, mapper.findReadableTicketData(userId, documentId).isEmpty());
            execute("UPDATE core.workspace_member SET status = 'ACTIVE' WHERE workspace_id = ?", workspaceId);
            execute("UPDATE core.app_user SET status = 'DISABLED' WHERE id = ?", userId);
            session.clearCache();
            assertEquals(true, mapper.findReadableTicketData(userId, documentId).isEmpty());
            execute("UPDATE core.app_user SET status = 'ACTIVE' WHERE id = ?", userId);
            execute("UPDATE core.workspace SET status = 'ARCHIVED' WHERE id = ?", workspaceId);
            session.clearCache();
            assertEquals(true, mapper.findReadableTicketData(userId, documentId).isEmpty());
        }
    }

    @Test
    void joinAccessQueryUsesCurrentMembershipAndExplicitWorkspace() throws SQLException {
        addEditorMembership();
        execute("UPDATE core.workspace SET permission_version = 21 WHERE id = ?", workspaceId);
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            var access = mapper.findReadableDocumentAccess(userId, workspaceId, documentId).orElseThrow();
            assertEquals("EDITOR", access.getRole()); assertEquals(21L, access.getPermissionVersion());
            assertEquals(documentId, access.getDocumentId()); assertEquals(workspaceId, access.getWorkspaceId());
            assertEquals(true, mapper.findReadableDocumentAccess(userId, otherWorkspaceId, documentId).isEmpty());
            assertEquals(true, mapper.findReadableDocumentAccess(userId, workspaceId, folderId).isEmpty());
            execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertEquals("VIEWER", mapper.findReadableDocumentAccess(userId, workspaceId, documentId).orElseThrow().getRole());
            execute("UPDATE core.workspace_member SET status = 'LEFT' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertEquals(true, mapper.findReadableDocumentAccess(userId, workspaceId, documentId).isEmpty());
        }
    }

    @Test
    void deletionEventsUseActualDocumentsAndRollBackWithTree() throws SQLException {
        Savepoint beforeDelete = connection.setSavepoint();
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            assertEquals(3, mapper.deleteSubtree(workspaceId, rootId, rootPath, 0L, 1000));
            assertEquals(List.of(documentId), ids("SELECT document_id FROM core.permission_event_outbox WHERE workspace_id = ? AND event_type = 'DOCUMENT_DELETED'", workspaceId));
            assertEquals(1, scalar("SELECT count(*) FROM core.permission_event_outbox WHERE workspace_id = ? AND user_id IS NULL AND workspace_permission_version IS NULL AND status = 'PENDING'", workspaceId));
            connection.rollback(beforeDelete);
            session.clearCache();
            assertEquals(4, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ?", workspaceId));
            assertEquals(0, scalar("SELECT count(*) FROM core.permission_event_outbox WHERE workspace_id = ?", workspaceId));
            assertEquals(1, mapper.deleteSubtree(workspaceId, secondRootId, "w" + workspaceId + ".n" + secondRootId, 0L, 1000));
            assertEquals(0, scalar("SELECT count(*) FROM core.permission_event_outbox WHERE workspace_id = ?", workspaceId));
        }
    }

    @Test
    void failedOutboxInsertCannotLeaveTreeDeleted() throws SQLException {
        execute("INSERT INTO core.permission_event_outbox(event_id,event_type,workspace_id,document_id,created_at,next_attempt_at) VALUES (gen_random_uuid(),'DOCUMENT_DELETED',?,?,now(),now())", workspaceId, documentId);
        Savepoint beforeDelete = connection.setSavepoint();
        try (SqlSession session = openMapperSession()) {
            assertThrows(org.apache.ibatis.exceptions.PersistenceException.class,
                    () -> session.getMapper(DocumentMapper.class).deleteSubtree(workspaceId, rootId, rootPath, 0L, 1000));
            connection.rollback(beforeDelete);
            assertEquals(4, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ?", workspaceId));
            assertEquals(1, scalar("SELECT count(*) FROM core.permission_event_outbox WHERE workspace_id = ?", workspaceId));
        }
    }

    @Test
    void actualDeleteRemovesNestedTreeButNotOtherRootsOrWorkspacesAndFreesName() throws SQLException {
        addEditorMembership();
        long foreign = nextId();
        insertNode(foreign, otherWorkspaceId, null, "foreign", "FOLDER", "w" + otherWorkspaceId + ".n" + foreign);
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            assertEquals(true, service.deleteNode(userId, workspaceId, rootId, 0L));
            assertEquals(List.of(secondRootId), ids("SELECT id FROM core.document_node WHERE workspace_id = ?", workspaceId));
            assertEquals(List.of(foreign), ids("SELECT id FROM core.document_node WHERE workspace_id = ?", otherWorkspaceId));
            assertThrows(DocumentNotFoundException.class, () -> service.deleteNode(userId, workspaceId, rootId, 0L));
            var replacement = service.createNode(userId, workspaceId,
                    new DocumentCreateDto(null, "root", DocumentNodeType.FOLDER));
            assertEquals("root", replacement.getName());
            // Old-ID retry must never delete a newly created node with the same name.
            assertThrows(DocumentNotFoundException.class, () -> service.deleteNode(userId, workspaceId, rootId, 0L));
            assertEquals(1, scalar("SELECT count(*) FROM core.document_node WHERE id = ?", replacement.getId()));
            assertEquals(true, service.deleteNode(userId, workspaceId, secondRootId, 0L));
        }
    }

    @Test
    void actualDeleteLeafGuardsVersionWorkspaceAndPermissions() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            assertThrows(DocumentNotFoundException.class, () -> service.deleteNode(userId, workspaceId, nextId(), 0L));
            assertThrows(DocumentVersionConflictException.class, () -> service.deleteNode(userId, workspaceId, documentId, 1L));
            assertThrows(WorkspaceNotFoundException.class, () -> service.deleteNode(userId, otherWorkspaceId, documentId, 0L));
            execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceForbiddenException.class, () -> service.deleteNode(userId, workspaceId, documentId, 0L));
            execute("UPDATE core.workspace_member SET role = 'EDITOR', status = 'LEFT' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class, () -> service.deleteNode(userId, workspaceId, documentId, 0L));
            execute("UPDATE core.workspace_member SET status = 'ACTIVE' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertEquals(true, service.deleteNode(userId, workspaceId, documentId, 0L));
            assertEquals(List.of(rootId, folderId, secondRootId), ids("SELECT id FROM core.document_node WHERE workspace_id = ? ORDER BY id", workspaceId));
        }
    }

    @Test
    void actualDeleteRejects1001NodesAndAccepts1000WithoutPartialDeletion() throws SQLException {
        addEditorMembership();
        execute("""
                INSERT INTO core.document_node(id, workspace_id, parent_id, name, type, path, created_by, created_at, updated_at)
                SELECT generated.id, ?, ?, 'batch-' || generated.id, 'DOCUMENT',
                       CAST(? || '.n' || generated.id AS public.ltree), ?, now(), now()
                FROM (SELECT nextval(pg_get_serial_sequence('core.document_node', 'id')) AS id
                      FROM generate_series(1, 997)) AS generated
                """, workspaceId, rootId, rootPath, userId);
        long excess = nextId();
        insertNode(excess, workspaceId, rootId, "excess", "DOCUMENT", rootPath + ".n" + excess);
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            var service = documentService(session);
            assertEquals(11, mapper.countSubtreeUpTo(workspaceId, rootPath, 11));
            assertThrows(DocumentDeleteLimitExceededException.class, () -> service.deleteNode(userId, workspaceId, rootId, 0L));
            assertEquals(0, mapper.deleteSubtree(workspaceId, rootId, rootPath, 0L, 1000));
            assertEquals(1002, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ?", workspaceId));
            assertEquals(true, service.deleteNode(userId, workspaceId, excess, 0L));
            assertEquals(true, service.deleteNode(userId, workspaceId, rootId, 0L));
            assertEquals(List.of(secondRootId), ids("SELECT id FROM core.document_node WHERE workspace_id = ?", workspaceId));
        }
    }

    @Test
    void actualDeleteSqlRechecksSourceVersionPathAndWorkspace() throws SQLException {
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            assertEquals(0, mapper.deleteSubtree(workspaceId, rootId, rootPath, 1L, 1000));
            assertEquals(0, mapper.deleteSubtree(otherWorkspaceId, rootId, rootPath, 0L, 1000));
            assertEquals(0, mapper.deleteSubtree(workspaceId, secondRootId, rootPath, 0L, 1000));
            assertEquals(4, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ?", workspaceId));
            assertEquals(3, mapper.deleteSubtree(workspaceId, rootId, rootPath, 0L, 1000));
        }
    }

    @Test
    void actualMoveRewritesMultipleLevelsAndCanReturnToRoot() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            var mapper = session.getMapper(DocumentMapper.class);
            var original = mapper.findById(workspaceId, rootId).orElseThrow();
            String movedPath = "w" + workspaceId + ".n" + secondRootId + ".n" + rootId;
            var moved = service.moveNode(userId, workspaceId, rootId, new DocumentMoveDto(secondRootId, 0L));
            assertEquals(movedPath, moved.getPath());
            assertEquals(secondRootId, moved.getParentId());
            assertEquals(1L, moved.getRowVersion());
            assertEquals(original.getName(), moved.getName());
            assertEquals(original.getCreatedAt(), moved.getCreatedAt());
            assertEquals(original.getCreatedBy(), moved.getCreatedBy());
            var folder = mapper.findById(workspaceId, folderId).orElseThrow();
            var document = mapper.findById(workspaceId, documentId).orElseThrow();
            assertEquals(movedPath + ".n" + folderId, folder.getPath());
            assertEquals(movedPath + ".n" + folderId + ".n" + documentId, document.getPath());
            assertEquals(rootId, folder.getParentId());
            assertEquals(folderId, document.getParentId());
            assertEquals(1L, folder.getRowVersion());
            assertEquals(1L, document.getRowVersion());
            assertEquals(moved.getUpdatedAt(), document.getUpdatedAt());
            assertEquals(0L, mapper.findById(workspaceId, secondRootId).orElseThrow().getRowVersion());
            var restored = service.moveNode(userId, workspaceId, rootId, new DocumentMoveDto(null, 1L));
            assertEquals(rootPath, restored.getPath());
            assertEquals(null, restored.getParentId());
            assertEquals(2L, restored.getRowVersion());
            assertEquals(rootPath + ".n" + folderId + ".n" + documentId,
                    mapper.findById(workspaceId, documentId).orElseThrow().getPath());
            assertEquals(2L, mapper.findById(workspaceId, documentId).orElseThrow().getRowVersion());
        }
    }

    @Test
    void actualMoveAllowsAncestorAndLeafMovesAndSameParentDoesNotWrite() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            var original = session.getMapper(DocumentMapper.class).findById(workspaceId, rootId).orElseThrow();
            var unchanged = service.moveNode(userId, workspaceId, rootId, new DocumentMoveDto(null, 0L));
            assertEquals(original.getUpdatedAt(), unchanged.getUpdatedAt());
            assertEquals(0L, unchanged.getRowVersion());
            var moved = service.moveNode(userId, workspaceId, documentId, new DocumentMoveDto(rootId, 0L));
            assertEquals(rootPath + ".n" + documentId, moved.getPath());
            assertEquals(rootId, moved.getParentId());
            assertEquals(1L, moved.getRowVersion());
            assertThrows(DocumentVersionConflictException.class,
                    () -> service.moveNode(userId, workspaceId, documentId, new DocumentMoveDto(rootId, 0L)));
            assertEquals(1L, service.moveNode(userId, workspaceId, documentId,
                    new DocumentMoveDto(rootId, 1L)).getRowVersion());
        }
    }

    @Test
    void actualMoveRejectsCyclesForeignNodesDocumentTargetsAndViewer() throws SQLException {
        addEditorMembership();
        long foreign = nextId();
        insertNode(foreign, otherWorkspaceId, null, "foreign", "FOLDER", "w" + otherWorkspaceId + ".n" + foreign);
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            for (long invalid : new long[]{rootId, folderId}) {
                assertThrows(DocumentMoveInvalidTargetException.class, () -> service.moveNode(userId, workspaceId,
                        rootId, new DocumentMoveDto(invalid, 0L)));
            }
            assertThrows(DocumentParentNotFolderException.class, () -> service.moveNode(userId, workspaceId,
                    rootId, new DocumentMoveDto(documentId, 0L)));
            assertThrows(DocumentParentNotFoundException.class, () -> service.moveNode(userId, workspaceId,
                    rootId, new DocumentMoveDto(foreign, 0L)));
            assertThrows(DocumentNotFoundException.class, () -> service.moveNode(userId, workspaceId,
                    foreign, new DocumentMoveDto(null, 0L)));
            execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceForbiddenException.class, () -> service.moveNode(userId, workspaceId,
                    rootId, new DocumentMoveDto(secondRootId, 0L)));
            assertEquals(0, scalar("SELECT sum(row_version) FROM core.document_node WHERE workspace_id = ?", workspaceId));
        }
    }

    @Test
    void actualMoveSqlGuardsWorkspaceOldPathAndVersion() throws SQLException {
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            String oldPath = rootPath + ".n" + folderId;
            String newPath = "w" + workspaceId + ".n" + folderId;
            var now = java.time.Instant.now();
            assertEquals(0, mapper.moveNode(otherWorkspaceId, folderId, null, oldPath, newPath, 0L, now));
            assertEquals(0, mapper.moveNode(workspaceId, folderId, null, rootPath, newPath, 0L, now));
            assertEquals(0, mapper.moveNode(workspaceId, folderId, null, oldPath, newPath, 1L, now));
            assertEquals(1, mapper.moveNode(workspaceId, folderId, null, oldPath, newPath, 0L, now));
            assertEquals(0, mapper.moveNode(workspaceId, folderId, null, oldPath, newPath, 0L, now));
            assertEquals(0, mapper.moveDescendants(otherWorkspaceId, folderId, oldPath, newPath, now));
            assertEquals(1, mapper.moveDescendants(workspaceId, folderId, oldPath, newPath, now));
            assertEquals(newPath + ".n" + documentId, mapper.findById(workspaceId, documentId).orElseThrow().getPath());
        }
    }

    @Test
    void springTransactionsRollBackMovesAndDeletesAndCommitSuccess() throws Exception {
        addEditorMembership();
        long collisionId = nextId();
        String targetPath = "w" + workspaceId + ".n" + secondRootId;
        insertNode(collisionId, workspaceId, secondRootId, "root", "FOLDER", targetPath + ".n" + collisionId);
        // Only this test commits isolated fixtures so a separate Spring-managed transaction can see them.
        connection.commit();
        try {
            var dataSource = new UnpooledDataSource("org.postgresql.Driver",
                    System.getenv("DOCUMENT_NODE_TEST_JDBC_URL"), System.getenv("DOCUMENT_NODE_TEST_DB_USER"),
                    System.getenv("DOCUMENT_NODE_TEST_DB_PASSWORD"));
            var config = new Configuration(new Environment("spring-move-test",
                    new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), dataSource));
            config.setMapUnderscoreToCamelCase(true);
            config.addMapper(DocumentMapper.class);
            config.addMapper(WorkspaceMapper.class);
            var template = new org.mybatis.spring.SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config));
            var realMapper = template.getMapper(DocumentMapper.class);
            var workspace = new WorkSpaceServiceImpl(template.getMapper(WorkspaceMapper.class), Clock.systemUTC(), references(null, template.getMapper(WorkspaceMapper.class), null, null), template.getMapper(com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper.class));
            var txManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
            DocumentService normal = transactionalService(realMapper, workspace, txManager);
            var request = new DocumentMoveDto(secondRootId, 0L);
            assertThrows(DocumentAlreadyExistedException.class,
                    () -> normal.moveNode(userId, workspaceId, rootId, request));
            assertOriginalTree();
            execute("DELETE FROM core.document_node WHERE id = ? AND workspace_id = ?", collisionId, workspaceId);
            connection.commit();

            for (boolean updateDescendantsBeforeFailure : new boolean[]{false, true}) {
                DocumentMapper failingMapper = mock(DocumentMapper.class, delegatesTo(realMapper));
                var failure = new IllegalStateException("deliberate failure inside transaction");
                doAnswer(invocation -> {
                    assertEquals(targetPath + ".n" + rootId, realMapper.findById(workspaceId, rootId).orElseThrow().getPath());
                    if (updateDescendantsBeforeFailure) {
                        assertEquals(2, realMapper.moveDescendants(workspaceId, rootId, rootPath,
                                targetPath + ".n" + rootId, invocation.getArgument(4)));
                        assertEquals(1L, realMapper.findById(workspaceId, documentId).orElseThrow().getRowVersion());
                    }
                    throw failure;
                }).when(failingMapper).moveDescendants(eq(workspaceId), eq(rootId), eq(rootPath),
                        eq(targetPath + ".n" + rootId), any());
                DocumentService failing = transactionalService(failingMapper, workspace, txManager);
                assertSame(failure, assertThrows(IllegalStateException.class,
                        () -> failing.moveNode(userId, workspaceId, rootId, request)));
                // A different JDBC connection sees the original data after the proxy has rolled back.
                assertOriginalTree();
            }
            normal.moveNode(userId, workspaceId, rootId, request);
            assertEquals(3, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ? AND row_version = 1", workspaceId));
            assertEquals(secondRootId, scalar("SELECT parent_id FROM core.document_node WHERE id = ?", rootId));
            assertEquals(3, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ? AND path <@ CAST(? AS public.ltree)",
                    workspaceId, targetPath + ".n" + rootId));
            for (boolean throwAfterDelete : new boolean[]{true, false}) {
                DocumentMapper failingMapper = mock(DocumentMapper.class, delegatesTo(realMapper));
                doAnswer(invocation -> {
                    assertEquals(3, realMapper.deleteSubtree(workspaceId, rootId, targetPath + ".n" + rootId, 1L, 1000));
                    if (throwAfterDelete) throw new IllegalStateException("deliberate failure after physical delete");
                    return 2; // Service must reject unexpected row counts and roll back too.
                }).when(failingMapper).deleteSubtree(workspaceId, rootId, targetPath + ".n" + rootId, 1L, 1000);
                DocumentService failing = transactionalService(failingMapper, workspace, txManager);
                if (throwAfterDelete) {
                    assertThrows(IllegalStateException.class, () -> failing.deleteNode(userId, workspaceId, rootId, 1L));
                } else {
                    assertThrows(DocumentVersionConflictException.class, () -> failing.deleteNode(userId, workspaceId, rootId, 1L));
                }
                assertEquals(3, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ? AND row_version = 1", workspaceId));
                assertEquals(secondRootId, scalar("SELECT parent_id FROM core.document_node WHERE id = ?", rootId));
            }
            assertEquals(true, normal.deleteNode(userId, workspaceId, rootId, 1L));
            assertEquals(List.of(secondRootId), ids("SELECT id FROM core.document_node WHERE workspace_id = ?", workspaceId));
        } finally {
            connection.rollback();
            // Exact fixture IDs only; never delete shared seed data or other workspaces.
            execute("DELETE FROM core.permission_event_outbox WHERE workspace_id IN (?, ?)", workspaceId, otherWorkspaceId);
            execute("DELETE FROM core.document_node WHERE workspace_id IN (?, ?)", workspaceId, otherWorkspaceId);
            execute("DELETE FROM core.workspace_member WHERE workspace_id IN (?, ?)", workspaceId, otherWorkspaceId);
            execute("DELETE FROM core.workspace WHERE id IN (?, ?)", workspaceId, otherWorkspaceId);
            execute("DELETE FROM core.app_user WHERE id = ?", userId);
            connection.commit();
        }
    }

    private DocumentService transactionalService(DocumentMapper mapper, WorkSpaceServiceImpl workspace,
            org.springframework.transaction.PlatformTransactionManager manager) {
        var target = new DocumentServiceImpl(mapper, workspace, Clock.systemUTC(), 1000, references(null, null, null, mapper));
        var interceptor = new org.springframework.transaction.interceptor.TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource());
        var proxy = new org.springframework.aop.framework.ProxyFactory(target);
        proxy.addAdvice(interceptor);
        return (DocumentService) proxy.getProxy();
    }

    private void assertOriginalTree() throws SQLException {
        assertEquals(0, scalar("SELECT sum(row_version) FROM core.document_node WHERE workspace_id = ?", workspaceId));
        assertEquals(3, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ? AND path <@ CAST(? AS public.ltree)",
                workspaceId, rootPath));
        assertEquals(1, scalar("SELECT count(*) FROM core.document_node WHERE id = ? AND parent_id IS NULL", rootId));
        assertEquals(1, scalar("SELECT count(*) FROM core.document_node WHERE id = ? AND path = CAST(? AS public.ltree)",
                documentId, rootPath + ".n" + folderId + ".n" + documentId));
    }

    @Test
    void actualRenameUpdatesNameAndVersionWithoutChangingDescendantPaths() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            var mapper = session.getMapper(DocumentMapper.class);
            var original = mapper.findById(workspaceId, rootId).orElseThrow();
            var folderBefore = mapper.findById(workspaceId, folderId).orElseThrow();
            var documentBefore = mapper.findById(workspaceId, documentId).orElseThrow();
            var renamed = service.renameNode(userId, workspaceId, rootId, new DocumentRenameDto("  renamed root  ", 0L));
            assertEquals("renamed root", renamed.getName());
            assertEquals(1L, renamed.getRowVersion());
            assertEquals(rootId, renamed.getId());
            assertEquals(workspaceId, renamed.getWorkspaceId());
            assertEquals(original.getParentId(), renamed.getParentId());
            assertEquals(original.getType(), renamed.getType());
            assertEquals(original.getPath(), renamed.getPath());
            assertEquals(original.getCreatedBy(), renamed.getCreatedBy());
            assertEquals(original.getCreatedAt(), renamed.getCreatedAt());
            assertEquals(folderBefore.getPath(), mapper.findById(workspaceId, folderId).orElseThrow().getPath());
            assertEquals(documentBefore.getPath(), mapper.findById(workspaceId, documentId).orElseThrow().getPath());
            assertThrows(DocumentVersionConflictException.class,
                    () -> service.renameNode(userId, workspaceId, rootId, new DocumentRenameDto("stale rename", 0L)));
            // 同名请求也进行版本化写入，返回新的版本；不存在成功却复用旧版本的特例。
            assertEquals(2L, service.renameNode(userId, workspaceId, rootId,
                    new DocumentRenameDto("renamed root", 1L)).getRowVersion());
            assertEquals("renamed root", mapper.findById(workspaceId, rootId).orElseThrow().getName());
        }
    }

    @Test
    void actualRenameReportsRootAndChildSiblingConflictsButAllowsOtherDirectories() throws SQLException {
        addEditorMembership();
        long siblingId = nextId();
        insertNode(siblingId, workspaceId, rootId, "sibling", "DOCUMENT", rootPath + ".n" + siblingId);
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            for (var request : List.of(new DocumentRenameDto("second", 0L), new DocumentRenameDto(" second ", 0L))) {
                Savepoint savepoint = connection.setSavepoint();
                try {
                    assertThrows(DocumentAlreadyExistedException.class,
                            () -> service.renameNode(userId, workspaceId, rootId, request));
                } finally {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                    session.clearCache();
                }
            }
            Savepoint savepoint = connection.setSavepoint();
            try {
                assertThrows(DocumentAlreadyExistedException.class,
                        () -> service.renameNode(userId, workspaceId, folderId, new DocumentRenameDto("sibling", 0L)));
            } finally {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
                session.clearCache();
            }
            assertEquals("root", session.getMapper(DocumentMapper.class).findById(workspaceId, rootId).orElseThrow().getName());
            assertEquals(0L, session.getMapper(DocumentMapper.class).findById(workspaceId, folderId).orElseThrow().getRowVersion());
            // 同一个名字在不同目录合法；根目录 ROOT 与 root 也不冲突。
            assertEquals("root", service.renameNode(userId, workspaceId, documentId,
                    new DocumentRenameDto("root", 0L)).getName());
            assertEquals("ROOT", service.renameNode(userId, workspaceId, secondRootId,
                    new DocumentRenameDto("ROOT", 0L)).getName());
        }
    }

    @Test
    void actualRenameSqlRejectsStaleVersionAndWrongWorkspace() throws SQLException {
        try (SqlSession session = openMapperSession()) {
            var mapper = session.getMapper(DocumentMapper.class);
            assertEquals(1, mapper.renameNode(workspaceId, documentId, "first winner", 0L, java.time.Instant.now()));
            assertEquals(0, mapper.renameNode(workspaceId, documentId, "stale loser", 0L, java.time.Instant.now()));
            assertEquals(0, mapper.renameNode(otherWorkspaceId, documentId, "wrong workspace", 1L, java.time.Instant.now()));
            var node = mapper.findById(workspaceId, documentId).orElseThrow();
            assertEquals("first winner", node.getName());
            assertEquals(1L, node.getRowVersion());
        }
    }

    @Test
    void actualRenameRejectsViewerInvisibleWorkspaceAndForeignNode() throws SQLException {
        addEditorMembership();
        long foreignNode = nextId();
        insertNode(foreignNode, otherWorkspaceId, null, "foreign", "DOCUMENT", "w" + otherWorkspaceId + ".n" + foreignNode);
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            assertThrows(DocumentNotFoundException.class, () -> service.renameNode(userId, workspaceId, foreignNode,
                    new DocumentRenameDto("bad", 0L)));
            assertThrows(WorkspaceNotFoundException.class, () -> service.renameNode(userId, otherWorkspaceId, foreignNode,
                    new DocumentRenameDto("bad", 0L)));
            execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceForbiddenException.class, () -> service.renameNode(userId, workspaceId, rootId,
                    new DocumentRenameDto("bad", 0L)));
            execute("UPDATE core.workspace_member SET role = 'EDITOR', status = 'LEFT' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class, () -> service.renameNode(userId, workspaceId, rootId,
                    new DocumentRenameDto("bad", 0L)));
            assertEquals("root", session.getMapper(DocumentMapper.class).findById(workspaceId, rootId).orElseThrow().getName());
        }
    }

    @Test
    void actualListQueryPaginatesRootsAndOnlyReturnsImmediateChildren() throws SQLException {
        addEditorMembership();
        long foreignRoot = nextId();
        insertNode(foreignRoot, otherWorkspaceId, null, "foreign", "FOLDER", "w" + otherWorkspaceId + ".n" + foreignRoot);
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            var firstPage = service.listChildren(userId, workspaceId, null, 0, 1);
            assertEquals(List.of(rootId), firstPage.stream().map(DocumentNode::getId).toList());
            assertEquals(rootPath, firstPage.getFirst().getPath());
            assertEquals(DocumentNodeType.FOLDER, firstPage.getFirst().getType());
            assertEquals(List.of(secondRootId), service.listChildren(userId, workspaceId, null, rootId, 1)
                    .stream().map(DocumentNode::getId).toList());
            assertEquals(List.of(), service.listChildren(userId, workspaceId, null, secondRootId, 1));
            assertEquals(List.of(folderId), service.listChildren(userId, workspaceId, rootId, 0, 50)
                    .stream().map(DocumentNode::getId).toList());
            assertEquals(List.of(documentId), service.listChildren(userId, workspaceId, folderId, 0, 50)
                    .stream().map(DocumentNode::getId).toList());
            assertEquals(List.of(), service.listChildren(userId, workspaceId, secondRootId, 0, 50));
            assertThrows(DocumentParentNotFoundException.class,
                    () -> service.listChildren(userId, workspaceId, foreignRoot, 0, 50));
            assertThrows(DocumentParentNotFolderException.class,
                    () -> service.listChildren(userId, workspaceId, documentId, 0, 50));
        }
    }

    @Test
    void actualListPermissionAllowsViewerButRejectsInactiveMembershipUserAndWorkspace() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
            assertEquals(2, service.listChildren(userId, workspaceId, null, 0, 50).size());
            assertThrows(WorkspaceNotFoundException.class,
                    () -> service.listChildren(userId, otherWorkspaceId, null, 0, 50));
            for (String status : List.of("LEFT", "SUSPENDED")) {
                execute("UPDATE core.workspace_member SET status = ? WHERE workspace_id = ?", status, workspaceId);
                session.clearCache();
                assertThrows(WorkspaceNotFoundException.class,
                        () -> service.listChildren(userId, workspaceId, null, 0, 50));
            }
            execute("UPDATE core.workspace_member SET status = 'ACTIVE' WHERE workspace_id = ?", workspaceId);
            execute("UPDATE core.app_user SET status = 'DISABLED' WHERE id = ?", userId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class,
                    () -> service.listChildren(userId, workspaceId, null, 0, 50));
            execute("UPDATE core.app_user SET status = 'ACTIVE' WHERE id = ?", userId);
            execute("UPDATE core.workspace SET status = 'ARCHIVED' WHERE id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class,
                    () -> service.listChildren(userId, workspaceId, null, 0, 50));
        }
    }

    @Test
    void rootNamesAreUniqueEvenWhenParentIsNull() throws SQLException {
        long id = nextId();
        expectViolation("23505", () -> insertNode(id, workspaceId, null, "root", "DOCUMENT",
                "w" + workspaceId + ".n" + id));
    }

    @Test
    void actualMyBatisMapperAndServicesCreatePathsAndReportSiblingConflicts() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            var root = service.createNode(userId, workspaceId,
                    new DocumentCreateDto(null, "  mapper root  ", DocumentNodeType.FOLDER));
            assertEquals("w" + workspaceId + ".n" + root.getId(), root.getPath());
            assertEquals("mapper root", root.getName());
            var child = service.createNode(userId, workspaceId,
                    new DocumentCreateDto(root.getId(), "mapper child", DocumentNodeType.DOCUMENT));
            assertEquals(root.getPath() + ".n" + child.getId(), child.getPath());
            var reloaded = session.getMapper(DocumentMapper.class).findById(workspaceId, child.getId()).orElseThrow();
            assertEquals(DocumentNodeType.DOCUMENT, reloaded.getType());
            assertEquals(child.getPath(), reloaded.getPath());
            assertEquals(0L, reloaded.getRowVersion());
            assertThrows(DocumentAlreadyExistedException.class, () -> service.createNode(userId, workspaceId,
                    new DocumentCreateDto(null, "mapper root", DocumentNodeType.DOCUMENT)));
            assertThrows(DocumentAlreadyExistedException.class, () -> service.createNode(userId, workspaceId,
                    new DocumentCreateDto(root.getId(), "mapper child", DocumentNodeType.FOLDER)));
        }
    }

    @Test
    void actualQueriesRejectCrossWorkspaceParentAndDocumentParent() throws SQLException {
        addEditorMembership();
        long foreignParent = nextId();
        insertNode(foreignParent, otherWorkspaceId, null, "foreign", "FOLDER", "w" + otherWorkspaceId + ".n" + foreignParent);
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            assertThrows(DocumentParentNotFoundException.class, () -> service.createNode(userId, workspaceId,
                    new DocumentCreateDto(foreignParent, "bad", DocumentNodeType.DOCUMENT)));
            assertThrows(DocumentParentNotFolderException.class, () -> service.createNode(userId, workspaceId,
                    new DocumentCreateDto(documentId, "bad", DocumentNodeType.DOCUMENT)));
        }
    }

    @Test
    void actualPermissionQueryRejectsViewerInactiveUserMemberAndWorkspace() throws SQLException {
        addEditorMembership();
        try (SqlSession session = openMapperSession()) {
            var service = documentService(session);
            var request = new DocumentCreateDto(null, "denied", DocumentNodeType.DOCUMENT);
            assertThrows(WorkspaceNotFoundException.class, () -> service.createNode(userId, otherWorkspaceId, request));
            execute("UPDATE core.workspace_member SET role = 'VIEWER' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceForbiddenException.class, () -> service.createNode(userId, workspaceId, request));
            execute("UPDATE core.workspace_member SET role = 'EDITOR', status = 'LEFT' WHERE workspace_id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class, () -> service.createNode(userId, workspaceId, request));
            execute("UPDATE core.workspace_member SET status = 'ACTIVE' WHERE workspace_id = ?", workspaceId);
            execute("UPDATE core.app_user SET status = 'DISABLED' WHERE id = ?", userId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class, () -> service.createNode(userId, workspaceId, request));
            execute("UPDATE core.app_user SET status = 'ACTIVE' WHERE id = ?", userId);
            execute("UPDATE core.workspace SET status = 'ARCHIVED' WHERE id = ?", workspaceId);
            session.clearCache();
            assertThrows(WorkspaceNotFoundException.class, () -> service.createNode(userId, workspaceId, request));
            assertEquals(4, scalar("SELECT count(*) FROM core.document_node WHERE workspace_id = ?", workspaceId));
        }
    }

    private void addEditorMembership() throws SQLException {
        execute("""
                INSERT INTO core.workspace_member(workspace_id, user_id, role, status, created_at, updated_at)
                VALUES (?, ?, 'EDITOR', 'ACTIVE', now(), now())
                """, workspaceId, userId);
    }

    private SqlSession openMapperSession() {
        var factory = new ManagedTransactionFactory();
        Properties properties = new Properties();
        properties.setProperty("closeConnection", "false");
        factory.setProperties(properties);
        // The test owns this JDBC transaction and rolls it back in @AfterEach.
        Configuration configuration = new Configuration(new Environment("schema-test", factory, new UnpooledDataSource()));
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(DocumentMapper.class);
        configuration.addMapper(WorkspaceMapper.class);
        return new SqlSessionFactoryBuilder().build(configuration).openSession(connection);
    }

    private DocumentServiceImpl documentService(SqlSession session) {
        var workspaceService = new WorkSpaceServiceImpl(session.getMapper(WorkspaceMapper.class), Clock.systemUTC(), references(null, session.getMapper(WorkspaceMapper.class), null, null), session.getMapper(com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper.class));
        return new DocumentServiceImpl(session.getMapper(DocumentMapper.class), workspaceService, Clock.systemUTC(), 1000, references(null, null, null, session.getMapper(DocumentMapper.class)));
    }

    @Test
    void foldersAndDocumentsShareSiblingNames() throws SQLException {
        long id = nextId();
        expectViolation("23505", () -> insertNode(id, workspaceId, rootId, "folder", "DOCUMENT",
                rootPath + ".n" + id));
    }

    @Test
    void sameNameIsAllowedInOtherParentsAndWorkspacesAndIsCaseSensitive() throws SQLException {
        long id = nextId();
        insertNode(id, workspaceId, secondRootId, "folder", "DOCUMENT",
                "w" + workspaceId + ".n" + secondRootId + ".n" + id);
        id = nextId();
        insertNode(id, otherWorkspaceId, null, "root", "FOLDER", "w" + otherWorkspaceId + ".n" + id);
        id = nextId();
        insertNode(id, workspaceId, null, "ROOT", "FOLDER", "w" + workspaceId + ".n" + id);
    }

    @Test
    void parentCannotBelongToAnotherWorkspace() throws SQLException {
        long id = nextId();
        expectViolation("23503", () -> insertNode(id, otherWorkspaceId, rootId, "child", "DOCUMENT",
                "w" + otherWorkspaceId + ".n" + rootId + ".n" + id));
    }

    @Test
    void parentMustExistAndCannotBeSelf() throws SQLException {
        long missingParent = nextId();
        long id = nextId();
        expectViolation("23503", () -> insertNode(id, workspaceId, missingParent, "missing", "DOCUMENT",
                "w" + workspaceId + ".n" + missingParent + ".n" + id));
        expectViolation("23514", () -> insertNode(id, workspaceId, id, "self", "FOLDER",
                "w" + workspaceId + ".n" + id + ".n" + id));
    }

    @Test
    void rejectsInvalidTypesNamesAndVersions() throws SQLException {
        expectViolation("23514", () -> execute("UPDATE core.document_node SET type = 'UNKNOWN' WHERE id = ?", rootId));
        for (String name : List.of("", " ", " leading", "trailing ", ".", "..", "a/b", "a\\b", "a\nb")) {
            expectViolation("23514", () -> execute("UPDATE core.document_node SET name = ? WHERE id = ?", name, rootId));
        }
        expectViolation("23514", () -> execute("UPDATE core.document_node SET row_version = -1 WHERE id = ?", rootId));
        expectViolation("23514", () -> execute("UPDATE core.document_node SET updated_at = created_at - interval '1 second' WHERE id = ?", rootId));
    }

    @Test
    void pathMustMatchWorkspaceSelfAndImmediateParent() throws SQLException {
        for (String path : List.of("w" + otherWorkspaceId + ".n" + rootId,
                "w" + workspaceId + ".n" + secondRootId, rootPath + ".n" + rootId)) {
            expectViolation("23514", () -> execute("UPDATE core.document_node SET path = CAST(? AS public.ltree) WHERE id = ?", path, rootId));
        }
        expectViolation("23514", () -> execute("UPDATE core.document_node SET path = CAST(? AS public.ltree) WHERE id = ?",
                "w" + workspaceId + ".n" + secondRootId + ".n" + folderId, folderId));
    }

    @Test
    void directChildrenAndSubtreeQueriesReturnDifferentScopes() throws SQLException {
        assertEquals(List.of(folderId), ids("SELECT id FROM core.document_node WHERE workspace_id = ? AND parent_id = ? ORDER BY id",
                workspaceId, rootId));
        assertEquals(List.of(rootId, folderId, documentId), ids("SELECT id FROM core.document_node WHERE workspace_id = ? AND path <@ CAST(? AS public.ltree) ORDER BY id",
                workspaceId, rootPath));
        assertEquals(List.of(rootId, secondRootId), ids("SELECT id FROM core.document_node WHERE workspace_id = ? AND parent_id IS NULL ORDER BY id", workspaceId));
    }

    @Test
    void renameDoesNotChangePathsAndParentDeletionDoesNotCascade() throws SQLException {
        execute("UPDATE core.document_node SET name = 'renamed' WHERE id = ?", rootId);
        try (PreparedStatement statement = statement("SELECT path::text FROM core.document_node WHERE id = ?", rootId);
             ResultSet rows = statement.executeQuery()) {
            rows.next();
            assertEquals(rootPath, rows.getString(1));
        }
        expectViolation("23503", () -> execute("DELETE FROM core.document_node WHERE id = ?", rootId));
    }

    private long createWorkspace() throws SQLException {
        return scalar("""
                INSERT INTO core.workspace(name, slug, owner_user_id, created_at, updated_at)
                VALUES ('schema test', ?, ?, now(), now()) RETURNING id
                """, "node-schema-" + UUID.randomUUID(), userId);
    }

    private long nextId() throws SQLException {
        return scalar("SELECT nextval(pg_get_serial_sequence('core.document_node', 'id'))");
    }

    private void insertNode(long id, long workspace, Long parent, String name, String type, String path) throws SQLException {
        execute("""
                INSERT INTO core.document_node(id, workspace_id, parent_id, name, type, path, created_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, CAST(? AS public.ltree), ?, now(), now())
                """, id, workspace, parent, name, type, path, userId);
    }

    private PreparedStatement statement(String sql, Object... parameters) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < parameters.length; i++) {
            statement.setObject(i + 1, parameters[i]);
        }
        return statement;
    }

    private void execute(String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = statement(sql, parameters)) {
            statement.executeUpdate();
        }
    }

    private long scalar(String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = statement(sql, parameters); ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private List<Long> ids(String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = statement(sql, parameters); ResultSet rows = statement.executeQuery()) {
            List<Long> ids = new ArrayList<>();
            while (rows.next()) {
                ids.add(rows.getLong(1));
            }
            return ids;
        }
    }

    private void expectViolation(String sqlState, SqlAction action) throws SQLException {
        Savepoint savepoint = connection.setSavepoint();
        try {
            SQLException exception = assertThrows(SQLException.class, action::run);
            assertEquals(sqlState, exception.getSQLState());
        } finally {
            connection.rollback(savepoint);
            connection.releaseSavepoint(savepoint);
        }
    }

    @FunctionalInterface
    private interface SqlAction {
        void run() throws SQLException;
    }
}
