package com.concordia.cloudcowork.core.file;

import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.file.exception.FileEditBusyException;
import com.concordia.cloudcowork.core.file.exception.FileEditLeaseLostException;
import com.concordia.cloudcowork.core.file.mapper.FileEditLeaseMapper;
import com.concordia.cloudcowork.core.file.model.entity.FileEditLease;
import com.concordia.cloudcowork.core.file.model.enums.FileEditMode;
import com.concordia.cloudcowork.core.file.service.impl.FileEditLeaseServiceImpl;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileEditLeaseServiceTest {
    private final FileEditLeaseMapper leases=mock(FileEditLeaseMapper.class);
    private final WorkspaceMapper workspaces=mock(WorkspaceMapper.class);
    private final FileEditLeaseServiceImpl service=new FileEditLeaseServiceImpl(leases,workspaces,30);
    private final UUID client=UUID.randomUUID(),token=UUID.randomUUID();
    private final FileEditLease permit=new FileEditLease();

    @BeforeEach void setup() {
        var workspace=new Workspace(); workspace.setCurrentUserRole("EDITOR");
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.of(workspace));
        when(leases.lockNode(7,9)).thenReturn(Optional.of(9L));
        permit.setToken(token.toString()); permit.setMode(FileEditMode.AGENT);
        when(leases.insert(anyString(),eq(9L),eq(1L),eq(client.toString()),anyString(),eq(30))).thenReturn(permit);
    }

    @Test void acquireLocksTheFileBeforePruningCheckingAndIssuing() {
        assertSame(permit,service.acquire(1,7,9,client,FileEditMode.AGENT));
        var order=inOrder(leases);
        order.verify(leases).lockNode(7,9);
        order.verify(leases).findClient(9,1,client.toString(),"AGENT");
        order.verify(leases).deleteExpired(9);
        order.verify(leases).conflicts(9,"AGENT");
        order.verify(leases).insert(anyString(),eq(9L),eq(1L),eq(client.toString()),eq("AGENT"),eq(30));
    }
    @Test void activeHumanOrAgentLeaseRefusesAgentAndDoesNotIssueAToken() {
        when(leases.conflicts(9,"AGENT")).thenReturn(true);
        assertThrows(FileEditBusyException.class,()->service.acquire(1,7,9,client,FileEditMode.AGENT));
        verify(leases,never()).insert(anyString(),anyLong(),anyLong(),anyString(),anyString(),anyInt());
    }
    @Test void activeAgentLeaseRefusesHumanFocus() {
        when(leases.conflicts(9,"HUMAN")).thenReturn(true);
        assertThrows(FileEditBusyException.class,()->service.acquire(1,7,9,client,FileEditMode.HUMAN));
    }
    @Test void concurrentHumanPermitsAreAllowedWhenNoAgentExists() {
        service.acquire(1,7,9,client,FileEditMode.HUMAN);
        verify(leases).conflicts(9,"HUMAN");
        verify(leases).insert(anyString(),eq(9L),eq(1L),eq(client.toString()),eq("HUMAN"),eq(30));
    }
    @Test void retriedSameClientAcquireKeepsItsTokenWithoutConflictAgainstItself() {
        when(leases.findClient(9,1,client.toString(),"AGENT")).thenReturn(Optional.of(permit));
        when(leases.renew(9,1,token.toString(),30)).thenReturn(Optional.of(permit));
        assertSame(permit,service.acquire(1,7,9,client,FileEditMode.AGENT));
        verify(leases,never()).conflicts(anyLong(),anyString());
        verify(leases,never()).insert(anyString(),anyLong(),anyLong(),anyString(),anyString(),anyInt());
    }
    @Test void expiredOrForeignTokenCannotRenewOrBecomeANewLease() {
        assertThrows(FileEditLeaseLostException.class,()->service.renew(1,7,9,token));
        verify(leases).lockNode(7,9); verify(leases).renew(9,1,token.toString(),30);
        verify(leases,never()).insert(anyString(),anyLong(),anyLong(),anyString(),anyString(),anyInt());
    }
    @Test void revokedUserCannotAcquireOrRenew() {
        var viewer=new Workspace(); viewer.setCurrentUserRole("VIEWER");
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.of(viewer));
        assertThrows(WorkspaceForbiddenException.class,()->service.acquire(1,7,9,client,FileEditMode.AGENT));
        assertThrows(WorkspaceForbiddenException.class,()->service.renew(1,7,9,token));
        verifyNoInteractions(leases);
    }
    @Test void permissionRevokedWhileWaitingForNodeLockPreventsNewPermit() {
        var editor=new Workspace(); editor.setCurrentUserRole("EDITOR");
        var viewer=new Workspace(); viewer.setCurrentUserRole("VIEWER");
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.of(editor),Optional.of(viewer));
        assertThrows(WorkspaceForbiddenException.class,()->service.acquire(1,7,9,client,FileEditMode.AGENT));
        verify(leases).lockNode(7,9); verify(leases,never()).deleteExpired(anyLong());
    }
    @Test void releaseIsOwnerScopedAndAllowedEvenAfterPermissionRevocation() {
        assertTrue(service.release(1,7,9,token));
        var order=inOrder(leases); order.verify(leases).lockNode(7,9); order.verify(leases).release(9,1,token.toString());
        verifyNoInteractions(workspaces);
    }
    @Test void deletedFileCannotAcquireButReleaseRemainsIdempotent() {
        when(leases.lockNode(7,9)).thenReturn(Optional.empty());
        assertThrows(DocumentNotFoundException.class,()->service.acquire(1,7,9,client,FileEditMode.HUMAN));
        assertTrue(service.release(1,7,9,token));
        verify(leases,never()).release(anyLong(),anyLong(),anyString());
    }
    @Test void rejectsAnUnsafeLeaseDuration() {
        assertThrows(IllegalArgumentException.class,()->new FileEditLeaseServiceImpl(leases,workspaces,2));
        assertThrows(IllegalArgumentException.class,()->new FileEditLeaseServiceImpl(leases,workspaces,121));
    }
}
