package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import static org.mockito.Mockito.*;

class DocumentCatchupSchedulingTest {
    @Test void drainsBacklogWithinBudgetAndContinuesFromSavedCursorNextTick() {
        var content=mock(DocumentContentService.class);
        var sync=mock(DocumentUpdateSyncService.class);
        when(content.generation(10)).thenReturn("generation");
        when(content.head(10)).thenReturn(40L);
        when(content.archived(10)).thenReturn(0L);
        when(sync.syncOnce(eq(10L),anyLong(),eq(8)))
                .thenAnswer(call->CompletableFuture.completedFuture((long)call.getArgument(1)+8));
        var service=new DocumentRealtimeServiceImpl(content,sync,Runnable::run,Runnable::run,100);
        ReflectionTestUtils.setField(service,"maxBatchesPerRound",2);
        ReflectionTestUtils.setField(service,"roundBudgetMs",1000L);
        var channel=new EmbeddedChannel();
        try {
            service.register(10,0,"generation",channel);
            ReflectionTestUtils.invokeMethod(service,"tick");
            verify(sync).syncOnce(10,0,8);
            verify(sync).syncOnce(10,8,8);
            verify(sync,never()).syncOnce(10,16,8);
            ReflectionTestUtils.invokeMethod(service,"tick");
            verify(sync).syncOnce(10,16,8);
            verify(sync).syncOnce(10,24,8);
            verify(sync,never()).syncOnce(10,32,8);
            ReflectionTestUtils.invokeMethod(service,"tick");
            verify(sync).syncOnce(10,32,8);
            verify(sync,never()).syncOnce(10,40,8);
        } finally {
            ReflectionTestUtils.invokeMethod(service,"stop");
            channel.finishAndReleaseAll();
        }
    }

    @Test void emptyBatchDoesNotSpinEvenIfSampledHeadIsAhead() {
        var content=mock(DocumentContentService.class);
        var sync=mock(DocumentUpdateSyncService.class);
        when(content.generation(10)).thenReturn("generation");
        when(content.head(10)).thenReturn(40L);
        when(sync.syncOnce(10,0,8)).thenReturn(CompletableFuture.completedFuture(0L));
        var service=new DocumentRealtimeServiceImpl(content,sync,Runnable::run,Runnable::run,100);
        var channel=new EmbeddedChannel();
        try {
            service.register(10,0,"generation",channel);
            ReflectionTestUtils.invokeMethod(service,"tick");
            verify(sync,times(1)).syncOnce(anyLong(),anyLong(),anyInt());
        } finally {
            ReflectionTestUtils.invokeMethod(service,"stop");
            channel.finishAndReleaseAll();
        }
    }

    @Test void archiveUsesFastRevisitOnlyWhileBacklogged() {
        var mapper=mock(DocumentArchiveMapper.class);
        var logs=mock(DocumentUpdateLogService.class);
        var codec=mock(YjsCodecClient.class);
        var tx=mock(TransactionTemplate.class);
        doAnswer(call->{
            ((java.util.function.Consumer<org.springframework.transaction.TransactionStatus>)call.getArgument(0)).accept(null);
            return null;
        }).when(tx).executeWithoutResult(any());
        when(mapper.snapshot(10,true,true)).thenReturn(new DocumentSnapshot(0,new byte[]{0,0}));
        when(logs.head(10)).thenReturn(16L);
        var update=new ServerUpdateDto();update.setServerSeq(8);update.setPayload(new byte[]{0,0});
        when(logs.readForArchive(10,0,32,1048576)).thenReturn(List.of(update));
        when(codec.merge(any(),anyList())).thenReturn(new byte[]{0,0});
        var service=new DocumentArchiveServiceImpl(mapper,logs,codec,tx,1000);
        try {
            service.archiveOnce(10);
            verify(mapper).defer(10,100);
            when(logs.head(10)).thenReturn(8L);
            service.archiveOnce(10);
            verify(mapper).defer(10,1000);
        } finally { ReflectionTestUtils.invokeMethod(service,"stop"); }
    }
}
