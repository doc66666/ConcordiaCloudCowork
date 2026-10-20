package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentRealtimeServiceImpl;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentOptimizationTest {
    @Test void rejectingWritesDoesNotBlockReadPumpOrRunWriteOnCaller() {
        var content = mock(DocumentContentService.class);
        var sync = mock(DocumentUpdateSyncService.class);
        when(content.watermarks(10)).thenReturn(new com.concordia.cloudcowork.collaborationservice.model.dto.DocumentWatermarksDto("g",1,0));
        when(sync.syncOnce(10,0,8)).thenReturn(CompletableFuture.completedFuture(1L));
        Executor full = task -> { throw new RejectedExecutionException("full"); };
        var service = new DocumentRealtimeServiceImpl(content,sync,Runnable::run,full,100);
        var channel = new EmbeddedChannel();
        try {
            var error = assertThrows(CompletionException.class,
                    () -> service.work(() -> { fail("Must not run on caller"); return 0; }).join());
            assertEquals(RealtimeErrorCode.SERVER_OVERLOADED, ((RealtimeRequestException)error.getCause()).getCode());
            service.register(10,0,"g",channel);
            ReflectionTestUtils.invokeMethod(service,"tick");
            verify(sync).syncOnce(10,0,8);
        } finally { ReflectionTestUtils.invokeMethod(service,"stop"); channel.finishAndReleaseAll(); }
    }
}
