package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.controller.DocumentTextController;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentTextServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;

class DocumentTextServiceTest {
    final DocumentArchiveMapper archive=mock(DocumentArchiveMapper.class);
    final DocumentUpdateLogService logs=mock(DocumentUpdateLogService.class);
    final DocumentContentService content=mock(DocumentContentService.class);
    final YjsCodecClient codec=mock(YjsCodecClient.class);
    final DocumentTextServiceImpl service=new DocumentTextServiceImpl(archive,logs,content,codec);
    final byte[] payload={0,0};
    void ready(long head) {
        when(logs.watermarks(11)).thenReturn(new DocumentWatermarksDto("epoch",head,0));
        when(logs.generation(11)).thenReturn("epoch");
        when(archive.snapshot(11,false,false)).thenReturn(new DocumentSnapshot(0,payload));
        when(codec.merge(any(),any())).thenReturn(payload);
        when(codec.materialize(payload)).thenReturn("hello world");
    }
    ServerUpdateDto update(long seq) {
        var u=new ServerUpdateDto();u.setDocumentId(11);u.setServerSeq(seq);u.setPayload(new byte[]{1});return u;
    }
    @Test void mergesAcceptedRedisTailAndCachesOnlyExactGenerationAndWatermark() {
        ready(1);when(logs.readForArchive(11,0,64,1024*1024)).thenReturn(List.of(update(1)));
        assertEquals("yjs:epoch:1",service.read(11,0,4).get("revision"));
        assertEquals("hell",service.read(11,0,4).get("text"));
        assertEquals(true,service.read(11,4,7).get("cached"));
        verify(codec,times(1)).materialize(payload);verify(archive,times(1)).snapshot(11,false,false);
        when(logs.watermarks(11)).thenReturn(new DocumentWatermarksDto("epoch",2,0));
        when(logs.readForArchive(11,0,64,1024*1024)).thenReturn(List.of(update(1),update(2)));
        assertEquals("yjs:epoch:2",service.read(11,0,20).get("revision"));
        verify(codec,times(2)).materialize(payload);
    }
    @Test void missingSequenceOrGenerationChangeNeverReturnsPartialText() {
        ready(2);when(logs.readForArchive(11,0,64,1024*1024)).thenReturn(List.of(update(2)));
        assertThrows(ResponseStatusException.class,()->service.read(11,0,100));verify(codec,never()).materialize(any());
        when(logs.readForArchive(11,0,64,1024*1024)).thenReturn(List.of(update(1),update(2)));
        when(logs.generation(11)).thenReturn("changed");
        assertThrows(ResponseStatusException.class,()->service.read(11,0,100));
    }
    @Test void usesDurableTailBeforeRedisAndStopsAtCapturedHead() {
        ready(2);var base=new DocumentSnapshot(0,payload);base.setDurableSeq(1);
        when(archive.snapshot(11,false,false)).thenReturn(base);
        when(archive.snapshotUpdates(11,0,1,64,1024*1024)).thenReturn(List.of(update(1)));
        when(logs.readForArchive(11,1,64,1024*1024)).thenReturn(List.of(update(2),update(3)));
        assertEquals("2",service.read(11,0,20).get("serverSeq"));
        verify(codec,times(2)).merge(eq(payload),argThat(items->items.size()==1));
    }
    @Test void paginationPreservesUnicodeAndCachedTextIsNotReturnedAfterDeletion() {
        ready(0);when(codec.materialize(payload)).thenReturn("a😀b");
        var first=service.read(11,0,2);assertEquals("a",first.get("text"));assertEquals(1,first.get("nextOffset"));
        assertEquals("😀",service.read(11,1,2).get("text"));
        when(logs.watermarks(11)).thenThrow(new com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException(
                com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,"deleted"));
        assertThrows(RuntimeException.class,()->service.read(11,0,4));
    }
    @Test void internalEndpointRequiresIndependentCredential() {
        var reader=mock(DocumentTextService.class);var controller=new DocumentTextController(reader,"fixture-service");
        assertThrows(ResponseStatusException.class,()->controller.read(11,0,20,null));
        assertThrows(ResponseStatusException.class,()->controller.read(11,0,20,"wrong"));
        verifyNoInteractions(reader);
        when(reader.read(11,0,20)).thenReturn(Map.of("text","authorized"));
        assertEquals("authorized",controller.read(11,0,20,"fixture-service").getBody().get("text"));
    }
}
