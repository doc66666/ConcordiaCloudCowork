package com.concordia.cloudcowork.core.document;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentRenameDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.impl.DocumentServiceImpl;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DocumentServiceImplTest {
    private final DocumentMapper mapper = mock(DocumentMapper.class);
    private final WorkSpaceService workspaceService = mock(WorkSpaceService.class);
    private final Instant now = Instant.parse("2026-09-27T08:00:00Z");
    private DocumentServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new DocumentServiceImpl(mapper, workspaceService, Clock.fixed(now, ZoneOffset.UTC), 1000, references(null, null, null, mapper));
    }

    @Test
    void createsRootWithAllocatedIdAndNormalizedName() {
        when(mapper.nextId()).thenReturn(10L);
        when(mapper.createNode(any())).thenReturn(1);
        DocumentNode node = service.createNode(8L, 7L, request(null, "  folder  ", DocumentNodeType.FOLDER));
        assertEquals(10L, node.getId());
        assertEquals(7L, node.getWorkspaceId());
        assertNull(node.getParentId());
        assertEquals("folder", node.getName());
        assertEquals("w7.n10", node.getPath());
        assertEquals(8L, node.getCreatedBy());
        assertEquals(now, node.getCreatedAt());
        assertEquals(now, node.getUpdatedAt());
        assertEquals(0L, node.getRowVersion());
        var order = inOrder(workspaceService, mapper);
        order.verify(workspaceService).requireEditableWorkspace(8L, 7L);
        order.verify(mapper).nextId();
        order.verify(mapper).createNode(node);
        verify(mapper, never()).findById(any(), any());
    }

    @Test
    void appendsIdToAuthoritativeParentPath() {
        DocumentNode parent = new DocumentNode();
        parent.setType(DocumentNodeType.FOLDER);
        parent.setPath("w7.n10.n20");
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(parent));
        when(mapper.nextId()).thenReturn(30L);
        when(mapper.createNode(any())).thenReturn(1);
        DocumentNode node = service.createNode(8L, 7L, request(20L, "notes", DocumentNodeType.DOCUMENT));
        assertEquals("w7.n10.n20.n30", node.getPath());
        assertEquals(20L, node.getParentId());
        assertEquals(DocumentNodeType.DOCUMENT, node.getType());
        var order = inOrder(workspaceService, mapper);
        order.verify(workspaceService).requireEditableWorkspace(8L, 7L);
        order.verify(mapper).findById(7L, 20L);
        order.verify(mapper).nextId();
        order.verify(mapper).createNode(node);
    }

    @Test
    void deniedPermissionStopsBeforeAnyNodeQueryOrInsert() {
        when(workspaceService.requireEditableWorkspace(8L, 7L)).thenThrow(new WorkspaceForbiddenException());
        assertThrows(WorkspaceForbiddenException.class,
                () -> service.createNode(8L, 7L, request(20L, "notes", DocumentNodeType.DOCUMENT)));
        verifyNoInteractions(mapper);
    }

    @Test
    void missingOrCrossWorkspaceParentIsNotTreatedAsRoot() {
        when(mapper.findById(7L, 20L)).thenReturn(Optional.empty());
        assertThrows(DocumentParentNotFoundException.class,
                () -> service.createNode(8L, 7L, request(20L, "notes", DocumentNodeType.DOCUMENT)));
        verify(mapper, never()).nextId();
        verify(mapper, never()).createNode(any());
    }

    @Test
    void cannotCreateChildOfDocument() {
        DocumentNode parent = new DocumentNode();
        parent.setType(DocumentNodeType.DOCUMENT);
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(parent));
        assertThrows(DocumentParentNotFolderException.class,
                () -> service.createNode(8L, 7L, request(20L, "notes", DocumentNodeType.DOCUMENT)));
        verify(mapper, never()).nextId();
    }

    @Test
    void invalidRequestDoesNotReachMapper() {
        for (String name : List.of("", " ", ".", "..", "a/b", "a\\b", "a\nb", "x".repeat(256))) {
            assertThrows(InvalidDocumentRequestException.class,
                    () -> service.createNode(8L, 7L, request(null, name, DocumentNodeType.FOLDER)));
        }
        assertThrows(InvalidDocumentRequestException.class, () -> service.createNode(8L, 7L, null));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.createNode(8L, 7L, request(null, null, DocumentNodeType.FOLDER)));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.createNode(8L, 7L, request(null, "ok", null)));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.createNode(8L, 7L, request(0L, "ok", DocumentNodeType.FOLDER)));
        verifyNoInteractions(mapper);
    }

    @Test
    void siblingConflictBecomesBusinessError() {
        when(mapper.nextId()).thenReturn(10L);
        when(mapper.createNode(any())).thenReturn(0);
        assertThrows(DocumentAlreadyExistedException.class,
                () -> service.createNode(8L, 7L, request(null, "notes", DocumentNodeType.DOCUMENT)));
    }

    @Test
    void unexpectedDatabaseErrorIsNotDisguisedAsDuplicateName() {
        when(mapper.nextId()).thenReturn(10L);
        var failure = new DataIntegrityViolationException("foreign key failure");
        when(mapper.createNode(any())).thenThrow(failure);
        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.createNode(8L, 7L, request(null, "notes", DocumentNodeType.DOCUMENT))));
    }

    @Test
    void unexpectedRowCountIsNotSuccess() {
        when(mapper.nextId()).thenReturn(10L);
        when(mapper.createNode(any())).thenReturn(2);
        assertThrows(IllegalStateException.class,
                () -> service.createNode(8L, 7L, request(null, "notes", DocumentNodeType.DOCUMENT)));
    }

    @Test
    void invalidAllocatedIdStopsInsert() {
        when(mapper.nextId()).thenReturn(null);
        assertThrows(IllegalStateException.class,
                () -> service.createNode(8L, 7L, request(null, "notes", DocumentNodeType.DOCUMENT)));
        verify(mapper, never()).createNode(any());
    }

    @Test
    void listsRootsForViewerWithoutRequiringEditPermission() {
        Workspace workspace = new Workspace();
        workspace.setCurrentUserRole("VIEWER");
        when(workspaceService.getWorkspace(8L, 7L)).thenReturn(workspace);
        var nodes = List.of(new DocumentNode());
        when(mapper.findChildren(7L, null, 0, 50)).thenReturn(nodes);
        assertSame(nodes, service.listChildren(8L, 7L, null, 0, 50));
        var order = inOrder(workspaceService, mapper);
        order.verify(workspaceService).getWorkspace(8L, 7L);
        order.verify(mapper).findChildren(7L, null, 0, 50);
        verify(workspaceService, never()).requireEditableWorkspace(any(), any());
        verify(mapper, never()).findById(any(), any());
    }

    @Test
    void validatesParentBeforeListingChildrenAndPassesCursor() {
        DocumentNode parent = new DocumentNode();
        parent.setType(DocumentNodeType.FOLDER);
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(parent));
        when(mapper.findChildren(7L, 20L, 30, 100)).thenReturn(List.of());
        assertEquals(List.of(), service.listChildren(8L, 7L, 20L, 30, 100));
        var order = inOrder(workspaceService, mapper);
        order.verify(workspaceService).getWorkspace(8L, 7L);
        order.verify(mapper).findById(7L, 20L);
        order.verify(mapper).findChildren(7L, 20L, 30, 100);
    }

    @Test
    void listDeniesInvisibleWorkspaceBeforeLookingAtNodes() {
        when(workspaceService.getWorkspace(8L, 7L)).thenThrow(new WorkspaceNotFoundException());
        assertThrows(WorkspaceNotFoundException.class, () -> service.listChildren(8L, 7L, 20L, 0, 50));
        verifyNoInteractions(mapper);
    }

    @Test
    void listRejectsMissingOrNonFolderParent() {
        when(mapper.findById(7L, 20L)).thenReturn(Optional.empty());
        assertThrows(DocumentParentNotFoundException.class, () -> service.listChildren(8L, 7L, 20L, 0, 50));
        DocumentNode parent = new DocumentNode();
        parent.setType(DocumentNodeType.DOCUMENT);
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(parent));
        assertThrows(DocumentParentNotFolderException.class, () -> service.listChildren(8L, 7L, 20L, 0, 50));
        verify(mapper, never()).findChildren(any(), any(), anyLong(), anyInt());
    }

    @Test
    void listRejectsInvalidParametersBeforeQuerying() {
        assertThrows(InvalidDocumentRequestException.class, () -> service.listChildren(8L, 0L, null, 0, 50));
        assertThrows(InvalidDocumentRequestException.class, () -> service.listChildren(8L, null, null, 0, 50));
        assertThrows(InvalidDocumentRequestException.class, () -> service.listChildren(8L, 7L, 0L, 0, 50));
        assertThrows(InvalidDocumentRequestException.class, () -> service.listChildren(8L, 7L, null, -1, 50));
        assertThrows(InvalidDocumentRequestException.class, () -> service.listChildren(8L, 7L, null, 0, 0));
        assertThrows(InvalidDocumentRequestException.class, () -> service.listChildren(8L, 7L, null, 0, 101));
        verifyNoInteractions(mapper, workspaceService);
    }

    @Test
    void renamesWithExpectedVersionAndReturnsDatabaseEntity() {
        DocumentNode original = existingNode();
        DocumentNode renamed = existingNode();
        renamed.setName("renamed");
        renamed.setRowVersion(1L);
        renamed.setUpdatedAt(now);
        when(mapper.findById(7L, 10L)).thenReturn(Optional.of(original), Optional.of(renamed));
        when(mapper.renameNode(7L, 10L, "renamed", 0L, now)).thenReturn(1);
        assertSame(renamed, service.renameNode(8L, 7L, 10L, new DocumentRenameDto("  renamed  ", 0L)));
        assertEquals("w7.n10", renamed.getPath());
        var order = inOrder(workspaceService, mapper);
        order.verify(workspaceService).requireEditableWorkspace(8L, 7L);
        order.verify(mapper).findById(7L, 10L);
        order.verify(mapper).renameNode(7L, 10L, "renamed", 0L, now);
        order.verify(mapper).findById(7L, 10L);
    }

    @Test
    void renameChecksPermissionBeforeQueryingNode() {
        when(workspaceService.requireEditableWorkspace(8L, 7L)).thenThrow(new WorkspaceForbiddenException());
        assertThrows(WorkspaceForbiddenException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("renamed", 0L)));
        verifyNoInteractions(mapper);
    }

    @Test
    void renameRejectsMissingOrForeignNode() {
        when(mapper.findById(7L, 10L)).thenReturn(Optional.empty());
        assertThrows(DocumentNotFoundException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("renamed", 0L)));
        verify(mapper, never()).renameNode(any(), any(), anyString(), anyLong(), any());
    }

    @Test
    void renameRejectsStaleVersionBeforeUpdate() {
        DocumentNode node = existingNode();
        node.setRowVersion(1L);
        when(mapper.findById(7L, 10L)).thenReturn(Optional.of(node));
        assertThrows(DocumentVersionConflictException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("renamed", 0L)));
        verify(mapper, never()).renameNode(any(), any(), anyString(), anyLong(), any());
    }

    @Test
    void conditionalUpdateFailureIsVersionConflictEvenAfterJavaCheckPassed() {
        when(mapper.findById(7L, 10L)).thenReturn(Optional.of(existingNode()));
        when(mapper.renameNode(7L, 10L, "renamed", 0L, now)).thenReturn(0);
        assertThrows(DocumentVersionConflictException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("renamed", 0L)));
        verify(mapper, times(1)).findById(7L, 10L);
    }

    @Test
    void renameMapsOnlySiblingNameUniqueViolationToBusinessError() {
        when(mapper.findById(7L, 10L)).thenReturn(Optional.of(existingNode()));
        var failure = databaseFailure("23505", "uk_document_node_sibling_name");
        doThrow(failure).when(mapper).renameNode(7L, 10L, "renamed", 0L, now);
        assertThrows(DocumentAlreadyExistedException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("renamed", 0L)));
    }

    @Test
    void renameDoesNotMisreportOtherConstraintsOrDatabaseFailures() {
        when(mapper.findById(7L, 10L)).thenReturn(Optional.of(existingNode()));
        for (var failure : List.of(databaseFailure("23505", "some_other_constraint"),
                databaseFailure("23503", "fk_document_node_workspace"),
                new DataIntegrityViolationException("test unavailable"))) {
            doThrow(failure).when(mapper).renameNode(7L, 10L, "renamed", 0L, now);
            assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                    () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("renamed", 0L))));
        }
    }

    @Test
    void renameRejectsInvalidNameAndVersionWithoutAccessingNodes() {
        for (String name : List.of("", " ", ".", "..", "a/b", "a\\b", "a\nb", "x".repeat(256))) {
            assertThrows(InvalidDocumentRequestException.class,
                    () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto(name, 0L)));
        }
        assertThrows(InvalidDocumentRequestException.class, () -> service.renameNode(8L, 7L, 10L, null));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto(null, 0L)));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("ok", null)));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.renameNode(8L, 7L, 10L, new DocumentRenameDto("ok", -1L)));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.renameNode(8L, 7L, 0L, new DocumentRenameDto("ok", 0L)));
        assertThrows(InvalidDocumentRequestException.class,
                () -> service.renameNode(8L, 0L, 10L, new DocumentRenameDto("ok", 0L)));
        verifyNoInteractions(mapper);
    }

    private DocumentNode existingNode() {
        DocumentNode node = new DocumentNode();
        node.setId(10L);
        node.setWorkspaceId(7L);
        node.setType(DocumentNodeType.FOLDER);
        node.setName("original");
        node.setPath("w7.n10");
        node.setRowVersion(0L);
        return node;
    }

    private DataIntegrityViolationException databaseFailure(String state, String constraint) {
        var message = mock(ServerErrorMessage.class);
        when(message.getSQLState()).thenReturn(state);
        when(message.getConstraint()).thenReturn(constraint);
        return new DataIntegrityViolationException("test constraint violation", new PSQLException(message, false));
    }

    private DocumentCreateDto request(Long parent, String name, DocumentNodeType type) {
        return new DocumentCreateDto(parent, name, type);
    }
}
