package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_IT",matches="true")
class DocumentArchiveBatchIntegrationTest {
    final DocumentContentClusterTest f = new DocumentContentClusterTest();
    @BeforeEach void setup() { f.setup(); f.content.initialize(10); }
    @AfterEach void cleanup() { f.cleanup(); }
    void append(int seq, byte[] payload) {
        var u=new ClientUpdateDto();u.setDocumentId(10);u.setClientInstanceId("123e4567-e89b-12d3-a456-426614174000");
        u.setClientSeq(seq);u.setGeneration(f.logs.generation(10));u.setPayload(payload);f.logs.append(u);
    }
    @Test void archives32AtOnceAndPreservesRealtimeEightAndCommittedWatermarks() {
        for(int i=1;i<=40;i++) append(i,DocumentContentClusterTest.ALPHA);
        assertThrows(IllegalArgumentException.class,()->f.logs.readAfter(10,0,32));
        assertEquals(8,f.logs.readAfter(10,0,8).size());
        f.archive.archiveOnce(10);
        assertEquals(32,f.logs.archived(10));assertEquals(32,f.mapper.metadata(10,false,false).getDurableSeq());
        assertEquals(0,f.mapper.snapshot(10,false,false).getServerSeq());
        assertEquals(32,f.jdbc.queryForObject("SELECT count(*) FROM collaboration.document_update WHERE scope=?",Long.class,f.scope));
        f.archive.archiveOnce(10);assertEquals(40,f.logs.archived(10));
        f.snapshots.compactOnce(10);
        assertEquals(40,f.mapper.snapshot(10,false,false).getServerSeq());
        assertArrayEquals(f.codec.merge(new byte[]{0,0},List.of(DocumentContentClusterTest.ALPHA)),f.mapper.snapshot(10,false,false).getPayload());
    }
    @Test void archiveByteBudgetReturnsOnlyAContiguousPrefixAndGapStillFails() {
        // Log-layer test: random bytes bypass codec deliberately; archive/merge is not invoked.
        byte[] payload=new byte[600*1024]; Arrays.fill(payload,(byte)1);
        append(1,payload);append(2,payload);
        assertEquals(1,f.logs.readForArchive(10,0,32,1024*1024).size());
        assertEquals(2,f.logs.readForArchive(10,1,32,1024*1024).getFirst().getServerSeq());
        f.redis.opsForStream().delete(f.keys.updates(10),"1-0");
        var error=assertThrows(RealtimeRequestException.class,()->f.logs.readForArchive(10,0,32,1024*1024));
        assertEquals(RealtimeErrorCode.RESYNC_REQUIRED,error.getCode());
    }
}
