package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.exception.DocumentAlreadyExistedException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFolderException;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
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

/**
 * Opt-in real PostgreSQL checks. Applies Flyway migrations to the selected development database;
 * all test users, workspaces and nodes are rolled back. Sequence gaps are normal.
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
        var workspaceService = new WorkSpaceServiceImpl(session.getMapper(WorkspaceMapper.class), Clock.systemUTC());
        return new DocumentServiceImpl(session.getMapper(DocumentMapper.class), workspaceService, Clock.systemUTC());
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
        expectViolation("23514", () -> execute("UPDATE core.document_node SET type = 'FILE' WHERE id = ?", rootId));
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
