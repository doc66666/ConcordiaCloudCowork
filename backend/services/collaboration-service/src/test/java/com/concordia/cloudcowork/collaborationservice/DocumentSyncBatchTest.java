package com.concordia.cloudcowork.collaborationservice;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentUpdateSyncServiceImpl;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentSyncBatchTest {
    @Test void completionCallbackMayImmediatelyStartNextBatch() {
        var content=mock(DocumentContentService.class);
        var broadcast=mock(DocumentUpdateBroadcastService.class);
        var update=new ServerUpdateDto();update.setServerSeq(1);
        when(content.readAfter(10,0,8)).thenReturn(List.of(update));
        when(content.readAfter(10,1,8)).thenReturn(List.of());
        var sent=new CompletableFuture<Void>();
        when(broadcast.broadcast(update)).thenReturn(sent);
        var sync=new DocumentUpdateSyncServiceImpl(content,broadcast,Runnable::run,1);
        var chained=sync.syncOnce(10,0,8).thenCompose(cursor->sync.syncOnce(10,cursor,8));
        sent.complete(null);
        assertEquals(1,chained.join());
    }
    @Test void sequentialDeliveryStopsOnFailureAndKeepsCallerCursor() {
        var content=mock(DocumentContentService.class);
        var broadcast=mock(DocumentUpdateBroadcastService.class);
        var a=new ServerUpdateDto();a.setServerSeq(105);
        var b=new ServerUpdateDto();b.setServerSeq(106);
        var c=new ServerUpdateDto();c.setServerSeq(107);
        when(content.readAfter(10,104,8)).thenReturn(List.of(a,b,c));
        var first=new CompletableFuture<Void>(); var second=new CompletableFuture<Void>();
        when(broadcast.broadcast(a)).thenReturn(first); when(broadcast.broadcast(b)).thenReturn(second);
        var sync=new DocumentUpdateSyncServiceImpl(content,broadcast,Runnable::run,8);
        var round=sync.syncOnce(10,104,8);
        verify(broadcast).broadcast(a);verify(broadcast,never()).broadcast(b); assertFalse(round.isDone());
        first.complete(null);verify(broadcast).broadcast(b);
        second.completeExceptionally(new IllegalStateException("socket failed"));
        assertThrows(CompletionException.class,round::join);verify(broadcast,never()).broadcast(c);
    }
    @Test void emptyBatchReturnsOriginalCursorAndCancellationDoesNotReleaseBusyGuardEarly() {
        var content=mock(DocumentContentService.class);var broadcast=mock(DocumentUpdateBroadcastService.class);
        when(content.readAfter(10,4,8)).thenReturn(List.of());
        var sync=new DocumentUpdateSyncServiceImpl(content,broadcast,Runnable::run,8);
        assertEquals(4,sync.syncOnce(10,4,8).join());
        var u=new ServerUpdateDto();u.setServerSeq(5);when(content.readAfter(10,4,8)).thenReturn(List.of(u));
        var send=new CompletableFuture<Void>();when(broadcast.broadcast(u)).thenReturn(send);
        var canceled=sync.syncOnce(10,4,8);canceled.cancel(false);
        assertTrue(sync.syncOnce(10,4,8).isCompletedExceptionally());
        send.complete(null);
        when(content.readAfter(10,5,8)).thenReturn(List.of());assertEquals(5,sync.syncOnce(10,5,8).join());
    }
}
