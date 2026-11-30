package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.config.DocumentArchiveConfig;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentRecoveryMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentRecoveryServiceImpl;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateLogService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Fault injection only touches a random test scope. No real business document is rolled back. */
@EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_IT",matches="true")
class DocumentRecoveryIntegrationTest {
    DocumentContentClusterTest f;
    DocumentRecoveryMapper tasks;
    DocumentRecoveryServiceImpl recovery;
    final List<DocumentRecoveryServiceImpl> services=new ArrayList<>();
    @BeforeEach void setup() {
        f=new DocumentContentClusterTest();f.setup();tasks=new DocumentRecoveryMapper(f.jdbc,f.scope);
        recovery=service(f.logs);f.content.setRecovery(recovery);f.archive.setRecovery(recovery);
    }
    DocumentRecoveryServiceImpl service(DocumentUpdateLogService logs) {
        var s=new DocumentRecoveryServiceImpl(f.mapper,tasks,logs,f.snapshots,new DocumentArchiveConfig().documentArchiveTransactions(f.ds),3,100);
        services.add(s);return s;
    }
    @AfterEach void cleanup() { services.forEach(s->ReflectionTestUtils.invokeMethod(s,"stop"));if(f!=null)f.cleanup(); }
    ClientUpdateDto update(long id,long seq,byte[] bytes,String client,String generation) {
        var u=new ClientUpdateDto();u.setDocumentId(id);u.setClientSeq(seq);u.setClientInstanceId(client);u.setPayload(bytes);u.setGeneration(generation);return u;
    }
    String corrupt() {
        String generation=f.content.initialize(10).getGeneration(),client=UUID.randomUUID().toString();
        f.logs.append(update(10,1,DocumentContentClusterTest.ALPHA,client,generation));f.archive.archiveOnce(10);
        f.logs.append(update(10,2,DocumentContentClusterTest.BETA,client,generation));
        f.logs.append(update(10,3,DocumentContentClusterTest.BANG,client,generation));
        f.redis.opsForStream().delete(f.keys.updates(10),"2-0");
        assertThrows(RuntimeException.class,()->f.content.readAfter(10,1,8));
        return generation;
    }
    String status() { return f.jdbc.queryForObject("SELECT status FROM collaboration.document_recovery WHERE scope=? AND document_id=10 ORDER BY created_at DESC LIMIT 1",String.class,f.scope); }
    @Test void boundedFallbackPreservesEvidenceAndRestoresBothNodesWithOneBaseline() throws Exception {
        String oldGeneration=corrupt();
        var a=f.node();var b=f.node();
        assertThrows(RuntimeException.class,()->f.content.initialize(10));
        recovery.runOnce(10);assertEquals("PENDING",status());
        recovery.runOnce(10);assertEquals("PENDING",status());
        recovery.runOnce(10);assertEquals("DEGRADED",status());
        var snapshot=f.content.initialize(10);
        assertEquals(0,snapshot.getServerSeq());assertEquals(1,snapshot.getDurableSeq());assertNotEquals("0",snapshot.getRecoveryId());
        assertEquals(1,f.jdbc.queryForObject("SELECT baseline_seq FROM collaboration.document_recovery WHERE scope=?",Long.class,f.scope));
        assertArrayEquals(DocumentContentClusterTest.ALPHA,f.jdbc.queryForObject(
                "SELECT baseline_snapshot FROM collaboration.document_recovery WHERE scope=?",byte[].class,f.scope));
        assertNotEquals(oldGeneration,snapshot.getGeneration());
        assertEquals(2,f.redis.opsForStream().size(f.keys.recoveryEvidence(10,snapshot.getRecoveryId(),"updates")));
        assertEquals(1,f.logs.head(10));
        var alice=f.connect(a);var bob=f.connect(b);
        assertArrayEquals(alice.snapshot.toByteArray(),bob.snapshot.toByteArray());
        assertTrue(alice.messages.stream().anyMatch(m->snapshot.getRecoveryId().equals(m.path("data").path("recoveryId").asText())));
        alice.update(1,DocumentContentClusterTest.BANG);bob.awaitSequence(2);f.archive.archiveOnce(10);
        assertEquals(2,f.logs.archived(10));
        assertThrows(RuntimeException.class,()->f.logs.append(update(10,9,DocumentContentClusterTest.BETA,UUID.randomUUID().toString(),oldGeneration)));
        assertEquals(Boolean.TRUE,f.jdbc.queryForObject("SELECT notification_pending FROM collaboration.document_recovery WHERE scope=?",Boolean.class,f.scope));
    }
    @Test void missingLogThatReappearsResolvesWithoutRollback() {
        String generation=corrupt();
        // Restore the missing historical entry via the existing archive fallback path, then preserve the log generation.
        var baseline=f.durableSnapshot(10);
        var updates=new ArrayList<com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto>();
        for(int i=2;i<=3;i++) {
            var u=new com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto();u.setDocumentId(10);u.setServerSeq(i);
            u.setClientInstanceId(UUID.randomUUID().toString());u.setClientSeq(i);u.setPayload(i==2?DocumentContentClusterTest.BETA:DocumentContentClusterTest.BANG);updates.add(u);
        }
        new DocumentArchiveConfig().documentArchiveTransactions(f.ds).executeWithoutResult(s->f.mapper.save(10,updates,
                f.codec.merge(baseline.getPayload(),List.of(DocumentContentClusterTest.BETA,DocumentContentClusterTest.BANG))));
        recovery.runOnce(10);assertEquals("RESOLVED",status());
        assertEquals(generation,f.logs.generation(10));assertEquals("0",f.mapper.snapshot(10,false,false).getRecoveryId());
    }
    @Test void multipleNodesClaimOnlyOneRecoveryAndOtherDocumentsContinue() throws Exception {
        corrupt();recovery.runOnce(10);recovery.runOnce(10);
        var other=service(f.logs);
        f.documentIds.add(11L);String g=f.content.initialize(11).getGeneration();
        f.logs.append(update(11,1,DocumentContentClusterTest.BETA,UUID.randomUUID().toString(),g));
        try(var pool=Executors.newFixedThreadPool(2)) {
            var x=pool.submit(()->recovery.runOnce(10));var y=pool.submit(()->other.runOnce(10));
            x.get(10,TimeUnit.SECONDS);y.get(10,TimeUnit.SECONDS);
        }
        assertEquals("DEGRADED",status());f.archive.archiveOnce(11);assertEquals(1,f.logs.archived(11));
        assertEquals(1,f.jdbc.queryForObject("SELECT count(*) FROM collaboration.document_recovery WHERE scope=?",Integer.class,f.scope));
    }
    @Test void unavailableStorageHasFiniteAttemptsAndDoesNotDestroyEvidence() {
        corrupt();
        var broken=spy(f.logs);doThrow(new IllegalStateException("Redis offline")).when(broken).readAfter(10,1,8);
        var worker=service(broken);
        for(int i=0;i<8;i++)worker.runOnce(10);
        assertEquals("FAILED",status());verify(broken,times(3)).readAfter(10,1,8);
        verify(broken,never()).quarantine(anyLong(),anyString());assertEquals(3,f.logs.head(10));
        recovery.request(10,"again");assertEquals("FAILED",status());
        assertFalse(f.mapper.due().contains(10L),"terminal failures must not occupy the normal archive queue");
    }
    @Test void restartResumesPreparedRecoveryWithoutReplacingOriginalEvidence() {
        corrupt();recovery.runOnce(10);recovery.runOnce(10);
        var broken=spy(f.logs);doThrow(new IllegalStateException("temporary failure")).when(broken).finishRecovery(anyLong(),anyLong());
        service(broken).runOnce(10);assertEquals("REBUILDING",status());
        String id=f.mapper.snapshot(10,false,false).getRecoveryId();
        service(f.logs).runOnce(10);assertEquals("DEGRADED",status());
        assertEquals(id,f.mapper.snapshot(10,false,false).getRecoveryId());
        assertEquals(2,f.redis.opsForStream().size(f.keys.recoveryEvidence(10,id,"updates")));
    }
    @Test void deletionCancelsRecoveryAndCannotResurrectDocument() {
        corrupt();f.mapper.markDeleted(10);f.logs.deleteDocument(10);
        recovery.runOnce(10);assertEquals("CANCELLED",status());
        assertThrows(RuntimeException.class,()->f.content.initialize(10));
        assertNull(f.logs.head(10));
    }
    @Test void backgroundArchiveCreatesAndCompletesRecoveryWithoutUserReconnect() throws Exception {
        corrupt();f.jdbc.update("DELETE FROM collaboration.document_recovery WHERE scope=?",f.scope);
        ReflectionTestUtils.invokeMethod(f.archive,"start");ReflectionTestUtils.invokeMethod(recovery,"start");
        DocumentContentClusterTest.await(()->"DEGRADED".equals(f.jdbc.queryForObject(
                "SELECT max(status) FROM collaboration.document_recovery WHERE scope=?",String.class,f.scope)));
        assertEquals(1,f.logs.head(10));
    }
    @Test void lostPublicationReplyIsResumedWithoutDuplicatingRecovery() {
        corrupt();recovery.runOnce(10);recovery.runOnce(10);
        var broken=spy(f.logs);
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("reply lost");}).when(broken).finishRecovery(anyLong(),anyLong());
        service(broken).runOnce(10);assertEquals("REBUILDING",status());
        String generation=f.logs.generation(10);
        service(f.logs).runOnce(10);assertEquals("DEGRADED",status());assertEquals(generation,f.logs.generation(10));
    }
    @Test void missingHeadPreservesSurvivingLogBeforeRestoringBaseline() {
        corrupt();f.redis.delete(f.keys.head(10));
        recovery.runOnce(10);recovery.runOnce(10);recovery.runOnce(10);
        assertEquals("DEGRADED",status());assertEquals(1,f.logs.head(10));
        String id=f.mapper.snapshot(10,false,false).getRecoveryId();
        assertEquals(2,f.redis.opsForStream().size(f.keys.recoveryEvidence(10,id,"updates")));
    }
    @Test void anOldClientCannotReplayBlindlyIntoARecoveredDocument() throws Exception {
        corrupt();recovery.runOnce(10);recovery.runOnce(10);recovery.runOnce(10);
        var node=f.node();String client=UUID.randomUUID().toString();
        var peer=new DocumentContentClusterTest.Peer(10,client);f.peers.add(peer);
        peer.ws=f.http.newWebSocketBuilder().header("Origin","http://localhost:5173")
                .buildAsync(java.net.URI.create("ws://127.0.0.1:"+node.port+"/realtime?ticket="+client),peer).get(5,TimeUnit.SECONDS);
        peer.send("JOIN",Map.of("documentId","10","clientInstanceId",client,"lastSeenServerSeq","0","schemaVersion",1));
        assertEquals(4406,peer.closed.get(5,TimeUnit.SECONDS));
        assertFalse(peer.messages.stream().anyMatch(m->"SYNC_READY".equals(m.path("type").asText())));
    }
}
