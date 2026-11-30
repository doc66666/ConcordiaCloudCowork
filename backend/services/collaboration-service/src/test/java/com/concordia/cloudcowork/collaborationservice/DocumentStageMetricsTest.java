package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** No services/ports/SQL: ensure measurement preserves original success/rollback/failure semantics. */
class DocumentStageMetricsTest {
    @Test void commitFailureIsNotMeasuredAsDurableSuccessAndDoesNotPublish() {
        var registry=new SimpleMeterRegistry();
        try {
            var mapper=mock(DocumentArchiveMapper.class);var logs=mock(DocumentUpdateLogService.class);
            var manager=mock(PlatformTransactionManager.class);
            when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            when(mapper.metadata(10,true,true)).thenReturn(new DocumentSnapshot(0,new byte[]{0,0}));
            when(logs.head(10)).thenReturn(1L);
            var update=new ServerUpdateDto();update.setServerSeq(1);
            when(logs.readForArchive(10,0,32,1024*1024)).thenReturn(List.of(update));
            doThrow(new IllegalStateException("commit failed")).when(manager).commit(any());
            var service=new DocumentArchiveServiceImpl(mapper,logs,new TransactionTemplate(manager),1000);
            service.setMetrics(new DocumentMetrics(registry));
            assertThrows(IllegalStateException.class,()->service.archiveOnce(10));
            assertEquals(1,count(registry,"archive_commit","failure"));
            assertEquals(1,count(registry,"archive_transaction","failure"));
            assertEquals(0,registry.get("ccw.document.archived.updates").counter().count());
            verify(logs,never()).markArchived(anyLong(),anyLong());
        } finally { registry.close(); }
    }
    @Test void publishFailureCannotEraseCommittedUpdates() {
        var registry=new SimpleMeterRegistry();
        try {
            var mapper=mock(DocumentArchiveMapper.class);var logs=mock(DocumentUpdateLogService.class);
            var manager=mock(PlatformTransactionManager.class);
            when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            when(mapper.metadata(10,true,true)).thenReturn(new DocumentSnapshot(0,new byte[]{0,0}));
            when(logs.head(10)).thenReturn(1L);
            var update=new ServerUpdateDto();update.setServerSeq(1);
            when(logs.readForArchive(10,0,32,1024*1024)).thenReturn(List.of(update));
            doThrow(new IllegalStateException("redis offline")).when(logs).markArchived(anyLong(),anyLong());
            var service=new DocumentArchiveServiceImpl(mapper,logs,new TransactionTemplate(manager),1000);
            service.setMetrics(new DocumentMetrics(registry));
            assertThrows(IllegalStateException.class,()->service.archiveOnce(10));
            assertEquals(1,count(registry,"archive_commit","success"));
            assertEquals(1,count(registry,"watermark_publish_transaction","failure"));
            assertEquals(1,registry.get("ccw.document.archived.updates").counter().count());
        } finally { registry.close(); }
    }
    @Test void callbackFailureRollsBackAndNeverRecordsACommit() {
        var registry=new SimpleMeterRegistry();
        try {
            var mapper=mock(DocumentArchiveMapper.class);var logs=mock(DocumentUpdateLogService.class);
            var manager=mock(PlatformTransactionManager.class);
            when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            when(mapper.metadata(10,true,true)).thenThrow(new IllegalStateException("SQL failed"));
            var service=new DocumentArchiveServiceImpl(mapper,logs,new TransactionTemplate(manager),1000);
            service.setMetrics(new DocumentMetrics(registry));
            assertThrows(IllegalStateException.class,()->service.archiveOnce(10));
            assertEquals(0,count(registry,"archive_commit","failure"));verify(manager).rollback(any());
            verify(manager,never()).commit(any());
        } finally { registry.close(); }
    }
    @Test void broadcastQueueAndWriteFailureAreMeasuredSeparately() {
        var registry=new SimpleMeterRegistry();
        try {
            var channel=new EmbeddedChannel();
            try {
                var sessions=mock(DocumentSessionService.class);when(sessions.findParticipants(10)).thenReturn(List.of(channel));
                var service=new DocumentUpdateBroadcastServiceImpl(sessions,100);
                service.setMetrics(new DocumentMetrics(registry));
                var update=new ServerUpdateDto();update.setDocumentId(10);update.setServerSeq(1);
                update.setClientInstanceId("00000000-0000-0000-0000-000000000001");update.setClientSeq(1);update.setPayload(new byte[]{0,0});
                var sent=service.broadcast(update);channel.runPendingTasks();
                assertTrue(sent.isCompletedExceptionally()); // No handler, same existing failure/close behavior.
                assertEquals(1,count(registry,"broadcast_queue","success"));
                assertEquals(1,count(registry,"broadcast_write","failure"));
            } finally {channel.finishAndReleaseAll();}
        } finally { registry.close(); }
    }
    static long count(SimpleMeterRegistry registry,String stage,String outcome) {
        return registry.get("ccw.document.stage").tags("stage",stage,"outcome",outcome).timer().count();
    }
}
