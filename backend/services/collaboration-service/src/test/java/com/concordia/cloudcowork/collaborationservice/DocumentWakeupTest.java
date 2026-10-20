package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.concurrent.CompletableFuture;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class DocumentWakeupTest {
    @Test void thousandsOfHintsCoalesceWithoutLosingAWakeupDuringAnInflightRead() throws Exception {
        var content=mock(DocumentContentService.class);var sync=mock(DocumentUpdateSyncService.class);
        when(content.watermarks(10)).thenReturn(new DocumentWatermarksDto("g",1,0),new DocumentWatermarksDto("g",2,0));
        var first=new CompletableFuture<Long>();var second=new CompletableFuture<Long>();
        when(sync.syncOnce(10,0,8)).thenReturn(first);when(sync.syncOnce(10,1,8)).thenReturn(second);
        var pump=new DocumentRealtimeServiceImpl(content,sync,Runnable::run,Runnable::run,100);
        var channel=new EmbeddedChannel();
        try {
            pump.register(10,0,"g",channel);pump.onUpdateAvailable(new DocumentUpdateAvailable(10));
            for(int i=0;i<1000;i++) pump.onUpdateAvailable(new DocumentUpdateAvailable(10));
            verify(sync,times(1)).syncOnce(anyLong(),anyLong(),anyInt());
            first.complete(1L);
            verify(sync,timeout(2000)).syncOnce(10,1,8);
            second.complete(2L);
            verify(sync,times(2)).syncOnce(anyLong(),anyLong(),anyInt());
            pump.onUpdateAvailable(new DocumentUpdateAvailable(999));
            verifyNoMoreInteractions(sync);
        } finally {ReflectionTestUtils.invokeMethod(pump,"stop");channel.finishAndReleaseAll();}
    }
    @Test void onlySuccessfulLogAppendsEmitHints() {
        var logs=mock(DocumentUpdateLogService.class);var notifier=mock(DocumentUpdateNotifier.class);
        var content=new DocumentContentServiceImpl(logs,mock(DocumentArchiveService.class),mock(YjsCodecClient.class));
        content.setNotifier(notifier);
        var update=new ClientUpdateDto();update.setDocumentId(10);update.setPayload(new byte[]{0,0});
        when(logs.append(update)).thenThrow(new IllegalStateException("offline"));
        assertThrows(IllegalStateException.class,()->content.append(update));verifyNoInteractions(notifier);
        var result=new DocumentUpdateAppendResultDto();
        doReturn(result).when(logs).append(update);
        content.append(update);verify(notifier).appended(10);
    }
}
