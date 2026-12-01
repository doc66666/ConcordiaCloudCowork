package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.client.DocumentTextClient;
import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.service.DocumentAccessService;
import com.concordia.cloudcowork.core.document.service.impl.WorkspaceReadServiceImpl;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;

class WorkspaceReadServiceTest {
    final DocumentMapper nodes=mock(DocumentMapper.class);
    final WorkspaceMapper workspaces=mock(WorkspaceMapper.class);
    final DocumentAccessService access=mock(DocumentAccessService.class);
    final DocumentTextClient remote=mock(DocumentTextClient.class);
    final WorkspaceReadServiceImpl service=new WorkspaceReadServiceImpl(nodes,workspaces,access,remote,"fixture-service");
    @Test void revocationBlocksMetadataBeforeAnyNodeQuery() {
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.empty());
        assertThrows(WorkspaceNotFoundException.class,()->service.nodes(1,7,List.of(11L)));
        verifyNoInteractions(nodes,remote);
    }
    @Test void batchIsScopedAndReauthorizesOnEveryRequest() {
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.of(new Workspace()),Optional.empty());
        when(nodes.findReadNodes(7,List.of(11L))).thenReturn(List.of());
        assertTrue(service.nodes(1,7,List.of(11L,11L)).isEmpty());
        assertThrows(WorkspaceNotFoundException.class,()->service.nodes(1,7,List.of(11L)));
        verify(nodes,times(1)).findReadNodes(7,List.of(11L));
        assertThrows(InvalidDocumentRequestException.class,()->service.nodes(1,7,Collections.nCopies(9,11L)));
    }
    @Test void directoryHasRealContinuationAndNoRecursiveQueries() {
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.of(new Workspace()));
        var a=new DocumentNode();a.setId(10L);var b=new DocumentNode();b.setId(20L);
        when(nodes.findReadTree(7,"w7",0,"",0,2)).thenReturn(List.of(a,b));
        var result=service.tree(1,7,null,0,1,"");
        assertEquals(true,result.get("more"));assertEquals(10L,result.get("nextAfterId"));
        assertEquals(List.of(a),result.get("items"));
        verify(nodes,times(1)).findReadTree(7,"w7",0,"",0,2);
    }
    @Test void wrongSpaceOrPermissionStopsRealtimeReadAndRevocationDuringReadDiscardsText() {
        doThrow(new DocumentNotFoundException()).when(access).findReadableAccess(1L,7L,11L);
        assertThrows(DocumentNotFoundException.class,()->service.text(1,7,11,0,100));
        verifyNoInteractions(remote);
        reset(access);
        when(access.findReadableAccess(1L,7L,11L)).thenReturn(null).thenThrow(new DocumentNotFoundException());
        when(remote.read(11,0,100,"fixture-service")).thenReturn(Map.of("text","must not leak"));
        assertThrows(DocumentNotFoundException.class,()->service.text(1,7,11,0,100));
        verify(access,times(2)).findReadableAccess(1L,7L,11L);
    }
}
