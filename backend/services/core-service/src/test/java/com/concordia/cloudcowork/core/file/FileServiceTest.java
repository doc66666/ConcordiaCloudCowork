package com.concordia.cloudcowork.core.file;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.file.mapper.FileMapper;
import com.concordia.cloudcowork.core.file.mapper.FileEditLeaseMapper;
import com.concordia.cloudcowork.core.file.exception.FileEditLeaseLostException;
import com.concordia.cloudcowork.core.file.model.entity.FileObject;
import com.concordia.cloudcowork.core.file.service.impl.FileServiceImpl;
import com.concordia.cloudcowork.core.file.storage.*;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.workspace.exception.*;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.*;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import java.io.ByteArrayInputStream;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileServiceTest {
    private final FileMapper files=mock(FileMapper.class);
    private final DocumentMapper nodes=mock(DocumentMapper.class);
    private final DocumentService docs=mock(DocumentService.class);
    private final WorkspaceMapper workspaces=mock(WorkspaceMapper.class);
    private final S3FileStorage storage=mock(S3FileStorage.class);
    private final RedissonClient redis=mock(RedissonClient.class);
    private final RLock lock=mock(RLock.class);
    private final PlatformTransactionManager tx=mock(PlatformTransactionManager.class);
    private final ReferenceDataService references=mock(ReferenceDataService.class);
    private final FileEditLeaseMapper leases=mock(FileEditLeaseMapper.class);
    private final UUID token=UUID.randomUUID();
    private final FileServiceImpl service=new FileServiceImpl(files,nodes,docs,workspaces,storage,redis,tx,1000,references,leases);
    private final MockMultipartFile body=new MockMultipartFile("file","报告.txt","text/html",new byte[]{1,2,3});

    @BeforeEach void setUp() throws Exception {
        visible("EDITOR");
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(1000,TimeUnit.MILLISECONDS)).thenReturn(true);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(files.complete(anyString())).thenReturn(1);
        when(files.insert(any())).thenReturn(1);
        var node=new DocumentNode(); node.setId(9L); node.setType(DocumentNodeType.FILE);
        when(docs.createFileNode(eq(1L),eq(7L),any())).thenReturn(node);
    }
    private void visible(String role) {
        var w=new Workspace(); w.setCurrentUserRole(role);
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.of(w));
    }
    @Test void viewerAndInvisibleUsersNeverUploadOrAccessStorage() {
        visible("VIEWER");
        assertThrows(WorkspaceForbiddenException.class,()->service.upload(1,7,null,body));
        when(workspaces.findVisibleById(7,1)).thenReturn(Optional.empty());
        assertThrows(WorkspaceNotFoundException.class,()->service.download(1,7,9));
        verifyNoInteractions(files,nodes,storage,redis,tx);
    }
    @Test void rejectsPathsAndOversizeBeforeStaging() {
        for(String name:new String[]{"../evil","a\\b",".."," ","a\nb"})
            assertThrows(InvalidDocumentRequestException.class,()->service.upload(1,7,null,new MockMultipartFile("file",name,"text/plain",new byte[]{1})));
        var tooLarge=mock(org.springframework.web.multipart.MultipartFile.class);
        when(tooLarge.getOriginalFilename()).thenReturn("large"); when(tooLarge.getSize()).thenReturn(FileServiceImpl.MAX_BYTES+1);
        assertThrows(MaxUploadSizeExceededException.class,()->service.upload(1,7,null,tooLarge));
        verifyNoInteractions(files,storage);
    }
    @Test void slowStorageIsOutsideDatabaseTransactionAndTreeLock() throws Exception {
        doAnswer(i->{verifyNoInteractions(tx,redis); return null;}).when(storage).put(anyString(),any(),eq(3L));
        assertEquals(9L,service.upload(1,7,null,body).getId());
        var order=inOrder(files,storage,docs,tx,lock);
        order.verify(files).stage(matches("files/7/[a-f0-9-]{36}"));
        order.verify(storage).put(anyString(),any(),eq(3L));
        order.verify(lock).tryLock(1000,TimeUnit.MILLISECONDS);
        order.verify(tx).getTransaction(any()); order.verify(files).complete(anyString());
        order.verify(docs).createFileNode(eq(1L),eq(7L),argThat(d->d.getName().equals("报告.txt") && d.getType()==DocumentNodeType.FILE));
        order.verify(files).insert(argThat(f->f.getSizeBytes()==3 && f.getNodeId()==9));
        order.verify(tx).commit(any()); order.verify(lock).unlock();
    }
    @Test void failedOrAmbiguousCommitNeverDeletesUploadedObjectDirectly() {
        doThrow(new IllegalStateException("commit acknowledgement lost")).when(tx).commit(any());
        assertThrows(IllegalStateException.class,()->service.upload(1,7,null,body));
        verify(storage,never()).delete(anyString()); verify(lock).unlock();
    }
    @Test void expiredStagingCannotPublishAnObjectAlreadyClaimedForCleanup() {
        when(files.complete(anyString())).thenReturn(0);
        assertThrows(FileStorageException.class,()->service.upload(1,7,null,body));
        verifyNoInteractions(docs); verify(tx).rollback(any()); verify(lock).unlock();
    }
    @Test void permissionsAreCheckedAgainAfterUpload() {
        doAnswer(i->{visible("VIEWER"); return null;}).when(storage).put(anyString(),any(),anyLong());
        assertThrows(WorkspaceForbiddenException.class,()->service.upload(1,7,null,body));
        verify(files,never()).complete(anyString()); verifyNoInteractions(docs); verify(storage,never()).delete(anyString());
    }
    @Test void oversizedReadIsRejectedBeforeAccessingObjectStorage() {
        var metadata=new FileObject();metadata.setSizeBytes(3*1024*1024);metadata.setRowVersion(2L);
        when(files.find(7,9)).thenReturn(Optional.of(metadata));
        assertThrows(com.concordia.cloudcowork.core.file.exception.FileReadTooLargeException.class,
                ()->service.download(1,7,9,2L,2L*1024*1024));
        verifyNoInteractions(storage);
    }
    @Test void viewerDownloadsCurrentNameAndStreamWithBoundedLength() throws Exception {
        visible("VIEWER");
        var metadata=new FileObject(); metadata.setName("renamed.bin"); metadata.setObjectKey("files/7/id"); metadata.setSizeBytes(3);
        when(files.find(7,9)).thenReturn(Optional.of(metadata));
        var input=spy(new ByteArrayInputStream(new byte[]{1,2,3})); when(storage.open("files/7/id")).thenReturn(input);
        var resource=service.download(1,7,9);
        assertEquals("renamed.bin",resource.getFilename()); assertEquals(3,resource.contentLength());
        try(var stream=resource.getInputStream()) { assertArrayEquals(new byte[]{1,2,3},stream.readAllBytes()); }
        verify(input).close();
    }

    private void editableFile() {
        var n=new DocumentNode(); n.setId(9L); n.setName("报告.txt"); n.setType(DocumentNodeType.FILE); n.setRowVersion(2L);
        when(nodes.findById(7L,9L)).thenReturn(Optional.of(n));
        var old=new FileObject(); old.setObjectKey("old-object"); old.setRowVersion(2L);
        when(files.find(7,9)).thenReturn(Optional.of(old));
        when(leases.lockNode(7,9)).thenReturn(Optional.of(9L));
        when(leases.isValid(9,1,token.toString())).thenReturn(true);
        when(files.advanceVersion(7,9,2,1,token.toString())).thenReturn(1);
        when(files.replace(eq(9L),anyString(),anyLong())).thenReturn(1);
    }
    @Test void replacementPublishesNewReferenceAndCleanupInSameTransaction() throws Exception {
        editableFile(); service.replace(1,7,9,2,token,body);
        var order=inOrder(files,storage,tx,references,lock,leases);
        order.verify(files).stage(anyString()); order.verify(storage).put(anyString(),any(),eq(3L));
        order.verify(lock).tryLock(anyLong(),any()); order.verify(tx).getTransaction(any());
        order.verify(leases).lockNode(7,9);
        order.verify(leases).isValid(9,1,token.toString());
        order.verify(files).advanceVersion(7,9,2,1,token.toString()); order.verify(files).find(7,9);
        order.verify(files).complete(anyString()); order.verify(files).replace(eq(9L),anyString(),eq(3L));
        order.verify(files).retire("old-object"); order.verify(references).documentChanged(9);
        order.verify(tx).commit(any()); order.verify(lock).unlock();
        verify(storage,never()).delete(anyString());
    }
    @Test void competingSaveRollsBackWithoutReplacingOrRetiringLiveObject() {
        editableFile(); when(files.advanceVersion(7,9,2,1,token.toString())).thenReturn(0);
        assertThrows(DocumentVersionConflictException.class,()->service.replace(1,7,9,2,token,body));
        verify(tx).rollback(any()); verify(files,never()).replace(anyLong(),anyString(),anyLong());
        verify(files,never()).retire(anyString()); verify(storage,never()).delete(anyString());
    }
    @Test void staleDownloadAndStaleSaveDoNotTouchObjectStorage() {
        editableFile();
        assertThrows(DocumentVersionConflictException.class,()->service.download(1,7,9,1L));
        assertThrows(DocumentVersionConflictException.class,()->service.replace(1,7,9,1,token,body));
        verifyNoInteractions(storage); verify(files,never()).stage(anyString());
    }
    @Test void revokedEditorCannotPublishAfterSlowUpload() {
        editableFile(); doAnswer(i->{visible("VIEWER"); return null;}).when(storage).put(anyString(),any(),anyLong());
        assertThrows(WorkspaceForbiddenException.class,()->service.replace(1,7,9,2,token,body));
        verify(files,never()).advanceVersion(anyLong(),anyLong(),anyLong(),anyLong(),anyString()); verify(tx).rollback(any());
    }
    @Test void missingOrForeignLeaseCannotStageBytes() {
        editableFile();
        assertThrows(FileEditLeaseLostException.class,()->service.replace(1,7,9,2,null,body));
        assertThrows(FileEditLeaseLostException.class,()->service.replace(1,7,9,2,UUID.randomUUID(),body));
        verify(files,never()).stage(anyString()); verifyNoInteractions(storage);
    }
    @Test void expiredDuringUploadCannotPublishOrRetireTheLiveObject() {
        editableFile(); when(leases.isValid(9,1,token.toString())).thenReturn(true,false);
        assertThrows(FileEditLeaseLostException.class,()->service.replace(1,7,9,2,token,body));
        verify(leases).lockNode(7,9);
        verify(files,never()).advanceVersion(anyLong(),anyLong(),anyLong(),anyLong(),anyString());
        verify(files,never()).replace(anyLong(),anyString(),anyLong()); verify(files,never()).retire(anyString());
        verify(tx).rollback(any()); verify(storage,never()).delete(anyString());
    }
    @Test void expiryAtFinalCasIsReportedAsLostLeaseAndRollsBack() {
        editableFile();
        when(leases.isValid(9,1,token.toString())).thenReturn(true,true,false);
        when(files.advanceVersion(7,9,2,1,token.toString())).thenReturn(0);
        assertThrows(FileEditLeaseLostException.class,()->service.replace(1,7,9,2,token,body));
        verify(files,never()).replace(anyLong(),anyString(),anyLong()); verify(tx).rollback(any());
    }
}
