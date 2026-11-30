package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.config.DocumentArchiveConfig;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.service.impl.DocumentDeletionServiceImpl;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_IT", matches="true")
class DocumentPresenceIntegrationTest {
    final DocumentContentClusterTest f = new DocumentContentClusterTest();
    @BeforeEach void setup() { f.setup(); }
    @AfterEach void cleanup() { f.cleanup(); }
    DocumentContentClusterTest.Node node(long heartbeatMs) throws Exception {
        var node = f.new Node(30, true, 1200, heartbeatMs); f.nodes.add(node); return node;
    }
    static JsonNode snapshot(DocumentContentClusterTest.Peer peer) {
        return peer.messages.stream().filter(m -> "PRESENCE_SNAPSHOT".equals(m.path("type").asText()))
                .reduce((a,b) -> b).map(m -> m.path("data")).orElse(DocumentContentClusterTest.JSON.createObjectNode());
    }
    static String id(DocumentContentClusterTest.Peer peer) {
        return peer.messages.stream().filter(m -> "HELLO".equals(m.path("type").asText())).findFirst().orElseThrow()
                .path("data").path("connectionId").asText();
    }
    static JsonNode member(DocumentContentClusterTest.Peer peer, String connectionId) {
        for (var member : snapshot(peer).path("participants"))
            if(connectionId.equals(member.path("connectionId").asText())) return member;
        return null;
    }
    @Test void crossNodePresenceUsesTrustedIdentityAndIsolatesDocumentsWithoutSqlWrites() throws Exception {
        var a = node(30000); var b = node(30000);
        var alice = f.connect(a); var bob = f.connect(b);
        String client = UUID.randomUUID().toString(); var other = f.connect(b.port,11,client,"11."+client);
        DocumentContentClusterTest.await(() -> snapshot(alice).path("participants").size()==2 && snapshot(bob).path("participants").size()==2);
        assertNotEquals(id(alice),id(bob));
        assertEquals("8",member(bob,id(alice)).path("userId").asText());
        alice.send("PRESENCE_UPDATE",Map.of("anchor","AAA=","head","AQI="));
        DocumentContentClusterTest.await(() -> "AQI=".equals(member(bob,id(alice)).path("head").asText()));
        DocumentContentClusterTest.await(() -> snapshot(other).path("participants").size()==1);
        assertNull(member(other,id(alice))); assertNull(member(other,id(bob)));
        // 未创建正文增量；只有 JOIN 的权限查询，不因光标更新调用 Core。
        assertEquals(0,f.logs.head(10)); assertTrue(f.mapper.readAfter(10,0,8).isEmpty());
        verify(a.access,times(1)).check(anyLong(),anyLong(),anyLong(), org.mockito.ArgumentMatchers.nullable(String.class));
        verify(b.access,times(2)).check(anyLong(),anyLong(),anyLong(), org.mockito.ArgumentMatchers.nullable(String.class));
        alice.send("PRESENCE_UPDATE",Map.of("anchor","AAA=","head","AAA=","userId","999"));
        DocumentContentClusterTest.await(() -> alice.messages.stream().anyMatch(m -> "MALFORMED_CONTROL_FRAME".equals(m.path("data").path("code").asText())));
        assertEquals("8",member(bob,id(alice)).path("userId").asText());
    }
    @Test void normalLeaveRemovesOnlyThatConnectionAndStoppedNodeExpiresWithoutDisconnectNotification() throws Exception {
        var a=node(30000);var b=node(30000);var alice=f.connect(a);var bob=f.connect(b);var tab=f.connect(a);
        DocumentContentClusterTest.await(() -> snapshot(bob).path("participants").size()==3);
        tab.send("LEAVE",Map.of("documentId","10")); assertEquals(1000,tab.closed.get(3,TimeUnit.SECONDS));
        DocumentContentClusterTest.await(() -> snapshot(bob).path("participants").size()==2);
        assertNotNull(member(bob,id(alice)));
        // 只停止 A 的续租，不调用 unregister；等价于节点无法发送离线通知。
        ReflectionTestUtils.invokeMethod(a.presence,"stop"); a.presenceWorkers.shutdown();
        DocumentContentClusterTest.await(() -> snapshot(bob).path("participants").size()==1);
        assertNull(member(bob,id(alice))); assertNotNull(member(bob,id(bob)));
    }
    @Test void readOnlyParticipantCanShareSelectionButCannotWriteText() throws Exception {
        var a=node(30000);var b=node(30000);
        when(a.access.check(anyLong(),anyLong(),anyLong(), org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer(call -> {
            var data=new DocumentAccessDto();data.setDocumentId(10L);data.setWorkspaceId(7L);
            data.setRole("VIEWER");data.setPermissionVersion(20L);return data;
        });
        var viewer=f.connect(a);var editor=f.connect(b);
        viewer.send("PRESENCE_UPDATE",Map.of("anchor","AAA=","head","AAA="));
        DocumentContentClusterTest.await(() -> member(editor,id(viewer))!=null && "AAA=".equals(member(editor,id(viewer)).path("head").asText()));
        viewer.update(1,DocumentContentClusterTest.ALPHA);
        DocumentContentClusterTest.await(() -> viewer.messages.stream().anyMatch(m -> "READ_ONLY".equals(m.path("data").path("code").asText())));
        assertEquals(0,f.logs.head(10)); assertFalse(viewer.closed.isDone());
    }
    @Test void deletionClosesConnectionsAndPreventsPresenceResurrection() throws Exception {
        var a=node(30000);var b=node(30000);var alice=f.connect(a);var bob=f.connect(b);
        DocumentContentClusterTest.await(() -> snapshot(bob).path("participants").size()==2);
        var deletion=new DocumentDeletionServiceImpl(f.mapper,f.logs,a.sessions,
                new DocumentArchiveConfig().documentArchiveTransactions(f.ds),ForkJoinPool.commonPool());
        deletion.delete(10).get(3,TimeUnit.SECONDS);
        assertEquals(4403,alice.closed.get(3,TimeUnit.SECONDS));assertEquals(4403,bob.closed.get(3,TimeUnit.SECONDS));
        DocumentContentClusterTest.await(() -> !f.redis.hasKey(f.keys.presenceMembers(10)) && !f.redis.hasKey(f.keys.presenceExpires(10)));
        assertEquals("DELETED",new String(f.redis.opsForValue().get(f.keys.generation(10)),java.nio.charset.StandardCharsets.UTF_8));
    }
    @Test void heartbeatReapsSilentConnectionButKeepsActivePeer() throws Exception {
        var a=node(1000);var silent=f.connect(a);var active=f.connect(a);
        try(var sender=Executors.newSingleThreadScheduledExecutor()) {
            sender.scheduleAtFixedRate(() -> active.send("PING",Map.of()),0,150,TimeUnit.MILLISECONDS);
            assertEquals(4408,silent.closed.get(4,TimeUnit.SECONDS));
            assertFalse(active.closed.isDone());
            DocumentContentClusterTest.await(() -> member(active,id(silent))==null && member(active,id(active))!=null);
        }
        assertEquals(4408,active.closed.get(4,TimeUnit.SECONDS));
    }
    @Test void boundedStateUsesConnectionIdentityAndLatestCursorIsCoalesced() throws Exception {
        var a=node(30000);String generation=f.content.initialize(10).getGeneration();
        List<EmbeddedChannel> channels=new ArrayList<>();
        try {
            for(int i=0;i<40;i++) {
                var channel=new EmbeddedChannel();channels.add(channel);
                String id=UUID.randomUUID().toString();
                a.presence.register(10,generation,id,WsTicketServiceTest.data(),channel);
                for(int j=0;j<100;j++) a.presence.update(10,id,"AAA=","AQI=");
            }
            DocumentContentClusterTest.await(() -> f.redis.opsForHash().size(f.keys.presenceMembers(10))==32);
            assertEquals(32,f.redis.opsForZSet().size(f.keys.presenceExpires(10)));
            for(var value:f.redis.opsForHash().values(f.keys.presenceMembers(10))) {
                var state=DocumentContentClusterTest.JSON.readTree((byte[])value);
                assertEquals("AQI=",state.path("head").asText());
            }
            assertEquals(0,f.logs.head(10));
        } finally {channels.forEach(EmbeddedChannel::finishAndReleaseAll);}
    }

    @Test void presenceStorageFailureReportsUnavailableWithoutBlockingTextAndRecovers() throws Exception {
        var a=node(30000);var b=node(30000);var alice=f.connect(a);var bob=f.connect(b);
        DocumentContentClusterTest.await(() -> snapshot(alice).path("participants").size()==2);
        var unavailable=spy(f.redis);
        doThrow(new IllegalStateException("presence-only injected failure")).when(unavailable).execute(
                any(org.springframework.data.redis.core.script.RedisScript.class),anyList(),any(Object[].class));
        ReflectionTestUtils.setField(a.presence,"redis",unavailable);
        try {
            DocumentContentClusterTest.await(() -> snapshot(alice).has("available") && !snapshot(alice).path("available").asBoolean());
            assertEquals(0,snapshot(alice).path("participants").size());
            alice.update(1,DocumentContentClusterTest.ALPHA);bob.awaitSequence(1);alice.awaitSequence(1);
            assertFalse(alice.closed.isDone());assertFalse(bob.closed.isDone());
        } finally {ReflectionTestUtils.setField(a.presence,"redis",f.redis);}
        DocumentContentClusterTest.await(() -> snapshot(alice).path("available").asBoolean() && snapshot(alice).path("participants").size()==2);
    }

    @Test void disconnectDuringInFlightRenewalIsRemovedByFollowingRound() throws Exception {
        var a=node(30000);var b=node(30000);var alice=f.connect(a);var bob=f.connect(b);
        DocumentContentClusterTest.await(() -> snapshot(bob).path("participants").size()==2);
        String aliceId=id(alice);
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var finished=new CountDownLatch(1);
        var once=new java.util.concurrent.atomic.AtomicBoolean();var slow=spy(f.redis);
        doAnswer(call -> {
            if(once.compareAndSet(false,true)) {
                entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));
                try {return call.callRealMethod();}finally {finished.countDown();}
            }
            return call.callRealMethod();
        }).when(slow).execute(any(org.springframework.data.redis.core.script.RedisScript.class),anyList(),any(Object[].class));
        ReflectionTestUtils.setField(a.presence,"redis",slow);
        try {
            assertTrue(entered.await(3,TimeUnit.SECONDS));alice.ws.abort();
            DocumentContentClusterTest.await(() -> a.sessions.participantCount(10)==0);
        } finally {release.countDown();}
        assertTrue(finished.await(3,TimeUnit.SECONDS));
        DocumentContentClusterTest.await(() -> !f.redis.opsForHash().hasKey(f.keys.presenceMembers(10),aliceId));
        DocumentContentClusterTest.await(() -> member(bob,aliceId)==null && member(bob,id(bob))!=null);
    }

    @Test void invalidSelectionPayloadsCannotForgeStateOrStayOpenIndefinitely() throws Exception {
        var a=node(30000);var alice=f.connect(a);
        alice.send("PRESENCE_UPDATE",Map.of("anchor","!bad!","head","AAA="));
        alice.send("PRESENCE_UPDATE",Map.of("anchor","A".repeat(260),"head","AAA="));
        alice.send("PRESENCE_UPDATE",Map.of("anchor","AAA=","head","AAA=","documentId","11"));
        assertEquals(4400,alice.closed.get(3,TimeUnit.SECONDS));
        assertEquals(0,f.logs.head(10));
    }

    @Test
    @SuppressWarnings("unchecked")
    void staleGenerationCannotEraseNewPresenceAndAbandonedKeysExpire() throws Exception {
        var a=node(30000);var alice=f.connect(a);
        DocumentContentClusterTest.await(() -> member(alice,id(alice))!=null);
        String oldGeneration=f.logs.generation(10);
        ReflectionTestUtils.invokeMethod(a.presence,"stop");a.presenceWorkers.shutdown();
        String newGeneration=UUID.randomUUID().toString();
        f.redis.opsForValue().set(f.keys.generation(10),newGeneration.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var b=node(30000);var bob=f.connect(b);
        DocumentContentClusterTest.await(() -> snapshot(bob).path("participants").size()==1 && member(bob,id(bob))!=null);
        var script=(org.springframework.data.redis.core.script.DefaultRedisScript<List>)ReflectionTestUtils.getField(a.presence,"script");
        var result=f.redis.execute(script,List.of(f.keys.presenceMembers(10),f.keys.presenceExpires(10),f.keys.generation(10)),
                oldGeneration.getBytes(java.nio.charset.StandardCharsets.UTF_8),new byte[]{'1','2','0','0'},new byte[]{'3','2'},new byte[]{'[',']'},
                DocumentContentClusterTest.JSON.writeValueAsBytes(List.of(id(bob))));
        assertEquals("STALE",new String((byte[])result.getFirst(),java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(f.redis.opsForHash().hasKey(f.keys.presenceMembers(10),id(bob)));
        ReflectionTestUtils.invokeMethod(b.presence,"stop");b.presenceWorkers.shutdown();
        DocumentContentClusterTest.await(() -> !f.redis.hasKey(f.keys.presenceMembers(10)) && !f.redis.hasKey(f.keys.presenceExpires(10)));
    }
}
