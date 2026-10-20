package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.config.DocumentArchiveConfig;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentSnapshotServiceImpl;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 此轮仅新增验收代码，未执行。必须使用升级后的 codec 与独立测试 scope。 */
@EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_IT",matches="true")
class DocumentSnapshotIntegrationTest {
    final DocumentArchiveBatchIntegrationTest f=new DocumentArchiveBatchIntegrationTest();
    @BeforeEach void setup() { f.setup(); }
    @AfterEach void cleanup() { f.cleanup(); }

    @Test void codecFailureCannotBlockDurableUpdatesAndRetryCompactsExistingHistory() {
        f.append(1,DocumentContentClusterTest.ALPHA);f.f.archive.archiveOnce(10);
        var codec=mock(YjsCodecClient.class);
        when(codec.merge(any(),anyList())).thenThrow(new IllegalStateException("codec unavailable"));
        var worker=new DocumentSnapshotServiceImpl(f.f.mapper,codec,
                new DocumentArchiveConfig().documentArchiveTransactions(f.f.ds),10000);
        try {
            assertThrows(IllegalStateException.class,()->worker.compactOnce(10));
            f.append(2,DocumentContentClusterTest.BANG);f.f.archive.archiveOnce(10);
            assertEquals(2,f.f.logs.archived(10));
            assertEquals(0,f.f.mapper.snapshot(10,false,false).getServerSeq());
            // 模拟领取延期到期。不是绕过生产的失败重试间隔。
            f.f.jdbc.update("UPDATE collaboration.document_state SET next_snapshot_at=now() WHERE scope=?",f.f.scope);
            f.f.snapshots.compactOnce(10);
            var state=f.f.mapper.snapshot(10,false,false);
            assertEquals(2,state.getServerSeq());assertEquals(2,state.getDurableSeq());
            assertArrayEquals(f.f.codec.merge(new byte[]{0,0},List.of(DocumentContentClusterTest.ALPHA,DocumentContentClusterTest.BANG)),state.getPayload());
            assertEquals(2,f.f.mapper.readAfter(10,0,8).size(),"compaction must retain recovery/dedup history");
        } finally { ReflectionTestUtils.invokeMethod(worker,"stop"); }
    }
    @Test void staleSnapshotCannotOverwriteDeletionRecoveryOrAnotherSnapshot() {
        f.append(1,DocumentContentClusterTest.ALPHA);f.f.archive.archiveOnce(10);
        byte[] payload=f.f.codec.merge(new byte[]{0,0},List.of(DocumentContentClusterTest.ALPHA));
        assertFalse(f.f.mapper.saveSnapshot(10,0,"different-recovery",1,payload,10000));
        assertTrue(f.f.mapper.saveSnapshot(10,0,"0",1,payload,10000));
        assertFalse(f.f.mapper.saveSnapshot(10,0,"0",1,payload,10000));
        f.append(2,DocumentContentClusterTest.BANG);f.f.archive.archiveOnce(10);
        f.f.mapper.markDeleted(10);
        assertFalse(f.f.mapper.saveSnapshot(10,1,"0",2,payload,10000));
    }
    @Test void compactionMergesMultipleCodecBatchesWithoutAdvancingOverMissingHistory() {
        for(int i=1;i<=130;i++) f.append(i,DocumentContentClusterTest.ALPHA);
        while(f.f.logs.archived(10)<130) f.f.archive.archiveOnce(10);
        f.f.snapshots.compactOnce(10);
        assertEquals(130,f.f.mapper.snapshot(10,false,false).getServerSeq());
        f.append(131,DocumentContentClusterTest.BANG);f.f.archive.archiveOnce(10);
        f.f.jdbc.update("DELETE FROM collaboration.document_update WHERE scope=? AND server_seq=131",f.f.scope);
        f.f.jdbc.update("UPDATE collaboration.document_state SET next_snapshot_at=now() WHERE scope=?",f.f.scope);
        assertThrows(IllegalStateException.class,()->f.f.snapshots.compactOnce(10));
        assertEquals(130,f.f.mapper.snapshot(10,false,false).getServerSeq());
        assertEquals(131,f.f.mapper.metadata(10,false,false).getDurableSeq());
    }
}
