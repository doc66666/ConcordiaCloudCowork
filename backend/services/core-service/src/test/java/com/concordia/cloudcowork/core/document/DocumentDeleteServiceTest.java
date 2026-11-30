package com.concordia.cloudcowork.core.document;

import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.service.impl.DocumentServiceImpl;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import java.time.Clock;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentDeleteServiceTest {
    private final DocumentMapper mapper = mock(DocumentMapper.class);
    private final WorkSpaceService workspace = mock(WorkSpaceService.class);
    private final DocumentServiceImpl service = new DocumentServiceImpl(mapper, workspace, Clock.systemUTC(), 3, references(null, null, null, mapper));

    @Test
    void deletesExactlyAtLimitAndChecksPermissionFirst() {
        source();
        when(mapper.countSubtreeUpTo(7L, "w7.n10", 4)).thenReturn(3);
        when(mapper.deleteSubtree(7L, 10L, "w7.n10", 0L, 3)).thenReturn(3);
        assertTrue(service.deleteNode(8L, 7L, 10L, 0L));
        var order = inOrder(workspace, mapper);
        order.verify(workspace).requireEditableWorkspace(8L, 7L);
        order.verify(mapper).findById(7L, 10L);
        order.verify(mapper).countSubtreeUpTo(7L, "w7.n10", 4);
        order.verify(mapper).queueFileCleanup(7L, "w7.n10");
        order.verify(mapper).deleteSubtree(7L, 10L, "w7.n10", 0L, 3);
    }

    @Test
    void overLimitNeverCallsDelete() {
        source();
        when(mapper.countSubtreeUpTo(7L, "w7.n10", 4)).thenReturn(4);
        assertThrows(DocumentDeleteLimitExceededException.class, () -> service.deleteNode(8L, 7L, 10L, 0L));
        verify(mapper, never()).deleteSubtree(any(), any(), anyString(), any(), anyInt());
    }

    @Test
    void deniedPermissionDoesNotReadNodes() {
        when(workspace.requireEditableWorkspace(8L, 7L)).thenThrow(new WorkspaceForbiddenException());
        assertThrows(WorkspaceForbiddenException.class, () -> service.deleteNode(8L, 7L, 10L, 0L));
        verifyNoInteractions(mapper);
    }

    @Test
    void missingNodeAndStaleVersionDoNotCountOrDelete() {
        assertThrows(DocumentNotFoundException.class, () -> service.deleteNode(8L, 7L, 10L, 0L));
        source();
        assertThrows(DocumentVersionConflictException.class, () -> service.deleteNode(8L, 7L, 10L, 1L));
        verify(mapper, never()).countSubtreeUpTo(any(), anyString(), anyInt());
        verify(mapper, never()).deleteSubtree(any(), any(), anyString(), any(), anyInt());
    }

    @Test
    void unexpectedDeleteCountsThrowSoTransactionCanRollBack() {
        source();
        when(mapper.countSubtreeUpTo(7L, "w7.n10", 4)).thenReturn(3);
        for (int affected : new int[]{0, 1, 4}) {
            when(mapper.deleteSubtree(7L, 10L, "w7.n10", 0L, 3)).thenReturn(affected);
            assertThrows(DocumentVersionConflictException.class, () -> service.deleteNode(8L, 7L, 10L, 0L));
        }
    }

    @Test
    void databaseFailureIsNotSwallowedOrMisreportedAsDuplicate() {
        source();
        when(mapper.countSubtreeUpTo(7L, "w7.n10", 4)).thenReturn(3);
        var failure = new DataIntegrityViolationException("test foreign key failure");
        when(mapper.deleteSubtree(7L, 10L, "w7.n10", 0L, 3)).thenThrow(failure);
        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.deleteNode(8L, 7L, 10L, 0L)));
    }

    @Test
    void invalidInputsAndInvalidConfigurationAreRejected() {
        for (Long id : new Long[]{null, 0L, -1L}) {
            assertThrows(InvalidDocumentRequestException.class, () -> service.deleteNode(8L, id, 10L, 0L));
            assertThrows(InvalidDocumentRequestException.class, () -> service.deleteNode(8L, 7L, id, 0L));
        }
        for (Long version : new Long[]{null, -1L}) {
            assertThrows(InvalidDocumentRequestException.class, () -> service.deleteNode(8L, 7L, 10L, version));
        }
        for (int limit : new int[]{0, -1, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new DocumentServiceImpl(mapper, workspace, Clock.systemUTC(), limit, references(null, null, null, mapper)));
        }
        verifyNoInteractions(mapper, workspace);
    }

    private void source() {
        var node = new DocumentNode();
        node.setId(10L);
        node.setWorkspaceId(7L);
        node.setPath("w7.n10");
        node.setRowVersion(0L);
        when(mapper.findById(7L, 10L)).thenReturn(Optional.of(node));
    }
}
