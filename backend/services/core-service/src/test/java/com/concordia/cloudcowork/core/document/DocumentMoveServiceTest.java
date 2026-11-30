package com.concordia.cloudcowork.core.document;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentMoveDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.impl.DocumentServiceImpl;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentMoveServiceTest {
    private final DocumentMapper mapper = mock(DocumentMapper.class);
    private final WorkSpaceService workspace = mock(WorkSpaceService.class);
    private final Instant now = Instant.parse("2026-10-02T08:00:00Z");
    private final DocumentServiceImpl service = new DocumentServiceImpl(
            mapper, workspace, Clock.fixed(now, ZoneOffset.UTC), 1000, references(null, null, null, mapper));

    @ParameterizedTest
    @CsvSource({"80,w7.n80,w7.n80.n20", "10,w7.n10,w7.n10.n20",
            "100,w7.n100,w7.n100.n20"})
    void movesToOtherBranchAncestorAndSimilarLabel(Long targetId, String targetPath, String newPath) {
        DocumentNode source = node(20L, 15L, "w7.n10.n15.n20");
        DocumentNode result = node(20L, targetId, newPath);
        result.setRowVersion(1L);
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(source), Optional.of(result));
        when(mapper.findById(7L, targetId)).thenReturn(Optional.of(node(targetId, null, targetPath)));
        when(mapper.moveNode(7L, 20L, targetId, source.getPath(), newPath, 0L, now)).thenReturn(1);

        assertSame(result, service.moveNode(8L, 7L, 20L, new DocumentMoveDto(targetId, 0L)));
        var order = inOrder(workspace, mapper);
        order.verify(workspace).requireEditableWorkspace(8L, 7L);
        order.verify(mapper).findById(7L, 20L);
        order.verify(mapper).findById(7L, targetId);
        order.verify(mapper).moveNode(7L, 20L, targetId, source.getPath(), newPath, 0L, now);
        order.verify(mapper).moveDescendants(7L, 20L, source.getPath(), newPath, now);
        order.verify(mapper).findById(7L, 20L);
        assertEquals("w7.n10.n15.n20", source.getPath(), "Do not overwrite the old entity before SQL");
    }

    @Test
    void movesToRootAndAllowsZeroDescendants() {
        DocumentNode source = node(20L, 10L, "w7.n10.n20");
        DocumentNode result = node(20L, null, "w7.n20");
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(source), Optional.of(result));
        when(mapper.moveNode(7L, 20L, null, source.getPath(), "w7.n20", 0L, now)).thenReturn(1);
        assertSame(result, service.moveNode(8L, 7L, 20L, new DocumentMoveDto(null, 0L)));
        verify(mapper).moveDescendants(7L, 20L, "w7.n10.n20", "w7.n20", now);
    }

    @Test
    void sameParentIncludingRootIsNoOpButStillChecksVersionAndPermission() {
        for (Long parent : new Long[]{null, 10L}) {
            reset(mapper);
            DocumentNode source = node(20L, parent, parent == null ? "w7.n20" : "w7.n10.n20");
            when(mapper.findById(7L, 20L)).thenReturn(Optional.of(source));
            if (parent != null) when(mapper.findById(7L, parent)).thenReturn(Optional.of(node(10L, null, "w7.n10")));
            assertSame(source, service.moveNode(8L, 7L, 20L, new DocumentMoveDto(parent, 0L)));
            assertThrows(DocumentVersionConflictException.class,
                    () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(parent, 1L)));
            verifyNoWrites();
            assertEquals(0L, source.getRowVersion());
        }
        verify(workspace, times(4)).requireEditableWorkspace(8L, 7L);
    }

    @Test
    void deniesPermissionBeforeReadingAnyNode() {
        when(workspace.requireEditableWorkspace(8L, 7L)).thenThrow(new WorkspaceForbiddenException());
        assertThrows(WorkspaceForbiddenException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(null, 0L)));
        verifyNoInteractions(mapper);
    }

    @Test
    void rejectsInvalidParametersBeforeAnyDependency() {
        for (DocumentMoveDto request : new DocumentMoveDto[]{null, new DocumentMoveDto(null, null),
                new DocumentMoveDto(null, -1L), new DocumentMoveDto(0L, 0L), new DocumentMoveDto(-1L, 0L)}) {
            assertThrows(InvalidDocumentRequestException.class, () -> service.moveNode(8L, 7L, 20L, request));
        }
        for (Long badId : new Long[]{null, 0L, -1L}) {
            assertThrows(InvalidDocumentRequestException.class,
                    () -> service.moveNode(8L, badId, 20L, new DocumentMoveDto(null, 0L)));
            assertThrows(InvalidDocumentRequestException.class,
                    () -> service.moveNode(8L, 7L, badId, new DocumentMoveDto(null, 0L)));
        }
        verifyNoInteractions(mapper, workspace);
    }

    @Test
    void missingSourceAndMissingTargetAreNotRootMoves() {
        assertThrows(DocumentNotFoundException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(80L, 0L)));
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(node(20L, null, "w7.n20")));
        assertThrows(DocumentParentNotFoundException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(80L, 0L)));
        verifyNoWrites();
    }

    @Test
    void rejectsDocumentParentSelfAndDescendant() {
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(node(20L, null, "w7.n20")));
        assertThrows(DocumentMoveInvalidTargetException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(20L, 0L)));
        DocumentNode child = node(30L, 20L, "w7.n20.n30");
        when(mapper.findById(7L, 30L)).thenReturn(Optional.of(child));
        assertThrows(DocumentMoveInvalidTargetException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(30L, 0L)));
        child.setType(DocumentNodeType.DOCUMENT);
        assertThrows(DocumentParentNotFolderException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(30L, 0L)));
        verifyNoWrites();
    }

    @Test
    void completePathSegmentsDoNotConfuseN20WithN200() {
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(node(20L, null, "w7.n20")));
        when(mapper.findById(7L, 200L)).thenReturn(Optional.of(node(200L, null, "w7.n200")));
        when(mapper.moveNode(7L, 20L, 200L, "w7.n20", "w7.n200.n20", 0L, now)).thenReturn(1);
        service.moveNode(8L, 7L, 20L, new DocumentMoveDto(200L, 0L));
        verify(mapper).moveDescendants(7L, 20L, "w7.n20", "w7.n200.n20", now);
    }

    @Test
    void failedConditionalUpdateDoesNotTouchDescendants() {
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(node(20L, 10L, "w7.n10.n20")));
        assertThrows(DocumentVersionConflictException.class,
                () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(null, 0L)));
        verify(mapper, never()).moveDescendants(any(), any(), anyString(), anyString(), any());
        verify(mapper, times(1)).findById(7L, 20L);
    }

    @Test
    void onlySiblingConstraintIsReportedAsDuplicateAndOtherErrorsEscape() {
        when(mapper.findById(7L, 20L)).thenReturn(Optional.of(node(20L, 10L, "w7.n10.n20")));
        for (String constraint : new String[]{"uk_document_node_sibling_name", "some_other_constraint"}) {
            var message = mock(ServerErrorMessage.class);
            when(message.getSQLState()).thenReturn("23505");
            when(message.getConstraint()).thenReturn(constraint);
            var failure = new DataIntegrityViolationException("test", new PSQLException(message, false));
            doThrow(failure).when(mapper).moveNode(7L, 20L, null, "w7.n10.n20", "w7.n20", 0L, now);
            if (constraint.equals("uk_document_node_sibling_name")) {
                assertThrows(DocumentAlreadyExistedException.class,
                        () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(null, 0L)));
            } else {
                assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                        () -> service.moveNode(8L, 7L, 20L, new DocumentMoveDto(null, 0L))));
            }
        }
        verify(mapper, never()).moveDescendants(any(), any(), anyString(), anyString(), any());
    }

    private void verifyNoWrites() {
        verify(mapper, never()).moveNode(any(), any(), any(), anyString(), anyString(), any(), any());
        verify(mapper, never()).moveDescendants(any(), any(), anyString(), anyString(), any());
    }

    private DocumentNode node(Long id, Long parent, String path) {
        DocumentNode node = new DocumentNode();
        node.setId(id);
        node.setWorkspaceId(7L);
        node.setParentId(parent);
        node.setPath(path);
        node.setType(DocumentNodeType.FOLDER);
        node.setRowVersion(0L);
        return node;
    }
}
