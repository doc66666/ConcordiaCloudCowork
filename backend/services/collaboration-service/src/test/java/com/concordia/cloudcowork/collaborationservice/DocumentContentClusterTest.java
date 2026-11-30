package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.*;
import com.concordia.cloudcowork.collaborationservice.config.*;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.protocol.*;
import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import com.zaxxer.hikari.HikariDataSource;
import io.netty.channel.Channel;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32C;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 两个真实 Netty 实例 + 真实 Redis/PG/TS codec。Core 鉴权用受控替身，绝不改业务用户数据。 */
@EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_IT",matches="true")
class DocumentContentClusterTest {
    static final byte[] ALPHA=HexFormat.of().parseHex("01016500040107636f6e74656e7405416c70686100");
    static final byte[] BETA=HexFormat.of().parseHex("0101ca0100040107636f6e74656e74044265746100");
    static final byte[] BANG=HexFormat.of().parseHex("01016505846504012100");
    static final JsonMapper JSON=JsonMapper.builder().build();
    final String scope="it-"+UUID.randomUUID().toString().substring(0,16);
    final List<Node> nodes=new ArrayList<>();
    final List<Peer> peers=new ArrayList<>();
    final Set<Long> documentIds=new HashSet<>(Set.of(10L));
    HikariDataSource ds; JdbcTemplate jdbc; LettuceConnectionFactory factory; RedisTemplate<String,byte[]> redis;
    DocumentUpdateLogKeys keys; DocumentUpdateLogServiceImpl logs; DocumentArchiveMapper mapper;
    DocumentArchiveServiceImpl archive; DocumentContentServiceImpl content;
    DocumentSnapshotServiceImpl snapshots;
    YjsCodecClient codec;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void setup() {
        var ac=new DocumentArchiveConfig();
        ds=ac.documentArchiveDataSource("jdbc:postgresql://localhost:15433/collaboration?socketTimeout=15","collab_app","123456");
        jdbc=ac.documentArchiveJdbc(ds);
        var lc=new DocumentUpdateLogConfig();
        factory=lc.documentLogRedisConnectionFactory("localhost",16380,"123456"); factory.afterPropertiesSet(); factory.start();
        redis=lc.documentLogRedisTemplate(factory); redis.afterPropertiesSet();
        keys=new DocumentUpdateLogKeys(scope);
        logs=new DocumentUpdateLogServiceImpl(redis,lc.appendDocumentUpdateScript(),keys);
        mapper=new DocumentArchiveMapper(jdbc,scope);
        codec=new YjsCodecClient("http://localhost:18090","local-codec-development-token");
        archive=new DocumentArchiveServiceImpl(mapper,logs,ac.documentArchiveTransactions(ds),1000);
        snapshots=new DocumentSnapshotServiceImpl(mapper,codec,ac.documentArchiveTransactions(ds),10000);
        content=new DocumentContentServiceImpl(logs,archive,codec);
    }
    @AfterEach void cleanup() {
        for(var peer:peers) if(peer.ws!=null) peer.ws.abort();
        for(var node:nodes) node.stop();
        if(archive!=null) ReflectionTestUtils.invokeMethod(archive,"stop");
        if(snapshots!=null) ReflectionTestUtils.invokeMethod(snapshots,"stop");
        http.close();
        if(codec!=null) try { codec.close(); } catch(java.io.IOException e) { throw new IllegalStateException(e); }
        if(redis!=null) for(long id:documentIds)
            redis.delete(List.of(keys.head(id),keys.updates(id),keys.dedup(id),keys.archived(id),keys.generation(id),
                    keys.presenceMembers(id),keys.presenceExpires(id)));
        if(jdbc!=null) {
            if(redis!=null) for(var row:jdbc.queryForList("SELECT document_id,recovery_id FROM collaboration.document_recovery WHERE scope=?",scope)) {
                long id=((Number)row.get("document_id")).longValue();
                redis.delete(List.of("updates","head","dedup","archived","generation").stream()
                        .map(s->keys.recoveryEvidence(id,row.get("recovery_id").toString(),s)).toList());
            }
            jdbc.update("DELETE FROM collaboration.document_recovery WHERE scope=?",scope);
            jdbc.update("DELETE FROM collaboration.document_update WHERE scope=?",scope);
            jdbc.update("DELETE FROM collaboration.document_state WHERE scope=?",scope);
        }
        if(factory!=null) factory.destroy(); if(ds!=null) ds.close();
    }
    @Test void crossNodeDeliveryCatchupArchiveAndRedisLossRecovery() throws Exception {
        Node a=node(),b=node();
        Peer alice=connect(a),bob=connect(b);
        alice.update(1,ALPHA); bob.awaitSequence(1); alice.awaitSequence(1);
        alice.update(1,ALPHA);
        await(()->alice.messages.stream().anyMatch(m->"DUPLICATE".equals(m.path("data").path("status").asText())));
        assertEquals(1,logs.head(10));
        bob.update(1,BETA); alice.awaitSequence(2); bob.awaitSequence(2);
        archive.archiveOnce(10);
        await(()->alice.messages.stream().anyMatch(m->"2".equals(m.path("data").path("archivedSeq").asText())));
        assertEquals(2,mapper.metadata(10,false,false).getDurableSeq());
        assertEquals(0,mapper.metadata(10,false,false).getServerSeq());
        assertArrayEquals(codec.merge(new byte[]{0,0},List.of(ALPHA,BETA)),durableSnapshot(10).getPayload());

        bob.ws.abort(); alice.update(2,BANG); alice.awaitSequence(3);
        Peer reconnect=connect(b); reconnect.awaitSequence(3);
        assertEquals(0,reconnect.snapshotSeq); // 旧快照 + Redis/PG 尾部增量。
        archive.archiveOnce(10);
        String oldGeneration=content.generation(10);
        redis.delete(List.of(keys.head(10),keys.updates(10),keys.dedup(10),keys.archived(10),keys.generation(10)));
        // 不需要原来的 JVM 内存：JOIN 从独立 PG 快照、归档更新和去重身份重建 Redis。
        var recovered=content.initialize(10);
        assertEquals(0,recovered.getServerSeq());assertEquals(3,recovered.getDurableSeq());
        assertNotEquals(oldGeneration,recovered.getGeneration());
        Peer afterLoss=connect(a);afterLoss.awaitSequence(3);assertEquals(0,afterLoss.snapshotSeq);
        var original=update(alice.clientId,1,ALPHA,recovered.getGeneration());
        assertEquals(1,logs.append(original).getServerSeq());
        original.setGeneration(oldGeneration);
        assertThrows(com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException.class,()->logs.append(original));
        assertArrayEquals(codec.merge(new byte[]{0,0},List.of(ALPHA,BETA,BANG)),
                codec.merge(afterLoss.snapshot.toByteArray(),afterLoss.packets.stream().map(p->Arrays.copyOfRange(p,64,p.length)).toList()));

        a.stop(); Node restarted=node(); Peer restartPeer=connect(restarted);
        restartPeer.awaitSequence(3);assertEquals(0,restartPeer.snapshotSeq);
    }
    @Test void trimmedHistoryFallsBackToArchiveAndConcurrentRetriesAllocateOnce() throws Exception {
        var baseline=content.initialize(10);
        String id=UUID.randomUUID().toString();
        var request=update(id,1,ALPHA,baseline.getGeneration());
        try(var workers=Executors.newFixedThreadPool(8)) {
            var futures=new ArrayList<Future<Long>>();
            for(int i=0;i<24;i++) futures.add(workers.submit(()->logs.append(request).getServerSeq()));
            for(var future:futures) assertEquals(1,future.get(5,TimeUnit.SECONDS));
        }
        for(int i=2;i<=140;i++) logs.append(update(id,i,new byte[]{0,0},baseline.getGeneration()));
        while(logs.archived(10)<140) archive.archiveOnce(10);
        assertTrue(redis.opsForStream().size(keys.updates(10))<=128);
        var replay=content.readAfter(10,0,8);
        assertEquals(1,replay.getFirst().getServerSeq()); assertEquals(8,replay.getLast().getServerSeq());
        assertArrayEquals(ALPHA,replay.getFirst().getPayload());
        assertEquals(140,content.archived(10));
    }
    @Test void permissionChangeRejectsEditingWithoutPerUpdateCoreCalls() throws Exception {
        Node a=node(); Peer alice=connect(a);
        alice.update(1,ALPHA); alice.awaitSequence(1);
        verify(a.access,times(1)).check(anyLong(),anyLong(),anyLong(), org.mockito.ArgumentMatchers.nullable(String.class));
        a.registry.recordChangeVersion(7,8,21);
        alice.update(2,BANG);
        assertEquals(4403,alice.closed.get(5,TimeUnit.SECONDS));
        assertEquals(1,content.head(10));
    }
    @Test void invalidYjsNeverEntersLogAndConflictClosesOnlyOffendingConnection() throws Exception {
        Node a=node(); Peer alice=connect(a),bob=connect(a);
        alice.update(1,new byte[]{1}); assertEquals(4400,alice.closed.get(5,TimeUnit.SECONDS));
        assertEquals(0,content.head(10));
        bob.update(1,ALPHA); bob.awaitSequence(1);
        bob.update(1,BETA); assertEquals(4409,bob.closed.get(5,TimeUnit.SECONDS));
        assertEquals(1,content.head(10));
    }
    @Test void springContentProfileWiresIsolatedRedisAndArchivesInBackground() throws Exception {
        try(var context=new org.springframework.boot.builder.SpringApplicationBuilder(CollaborationServiceApplication.class)
                .web(org.springframework.boot.WebApplicationType.NONE).run(
                        "--app.document-log.enabled=true","--app.document-log.scope="+scope,
                        "--app.document-log.archive-interval-ms=100","--spring.cloud.nacos.discovery.enabled=false")) {
            var ticketRedis=context.getBean(org.springframework.data.redis.core.StringRedisTemplate.class);
            var logRedis=(RedisTemplate<?,?>)context.getBean("documentLogRedisTemplate");
            assertNotSame(ticketRedis.getConnectionFactory(),logRedis.getConnectionFactory());
            var actual=context.getBean(DocumentContentService.class);
            var snapshot=actual.initialize(10);
            actual.append(update(UUID.randomUUID().toString(),1,ALPHA,snapshot.getGeneration()));
            await(()->actual.archived(10)==1);
            assertEquals(1,mapper.metadata(10,false,false).getDurableSeq());
        }
    }
    @Test void archiveFailureNeverPublishesDurableProgressAndRetryCommitsAtomically() {
        var snapshot=content.initialize(10);
        content.append(update(UUID.randomUUID().toString(),1,ALPHA,snapshot.getGeneration()));
        var brokenMapper=spy(mapper);
        // 真实 INSERT 后抛错：验证事务回滚，不能只 mock 在 SQL 前失败。
        doAnswer(call->{call.callRealMethod();throw new IllegalStateException("database failure");})
                .when(brokenMapper).saveUpdates(anyLong(),anyList());
        var failedArchive=new DocumentArchiveServiceImpl(brokenMapper,logs,
                new DocumentArchiveConfig().documentArchiveTransactions(ds),1000);
        try {
            assertThrows(IllegalStateException.class,()->failedArchive.archiveOnce(10));
            assertEquals(0,logs.archived(10)); assertEquals(0,mapper.metadata(10,false,false).getDurableSeq());
            assertTrue(mapper.readAfter(10,0,8).isEmpty());
            archive.archiveOnce(10);
            assertEquals(1,logs.archived(10)); assertEquals(1,mapper.readAfter(10,0,8).size());
        } finally { ReflectionTestUtils.invokeMethod(failedArchive,"stop"); }
    }
    @Test void missingHeadAloneCannotEraseSurvivingUnarchivedUpdates() {
        var snapshot=content.initialize(10);
        content.append(update(UUID.randomUUID().toString(),1,ALPHA,snapshot.getGeneration()));
        redis.delete(keys.head(10));
        assertThrows(com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException.class,()->content.initialize(10));
        assertEquals(1,redis.opsForStream().size(keys.updates(10)));
    }
    @Test
    @EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_BENCHMARK",matches="true")
    void repeatableTwoNodePerformanceBaseline() throws Exception {
        new DocumentPerformanceBaseline(this).run();
    }
    private ClientUpdateDto update(String client,long seq,byte[] payload,String generation) {
        var update=new ClientUpdateDto(); update.setDocumentId(10); update.setClientInstanceId(client);
        update.setClientSeq(seq); update.setPayload(payload); update.setGeneration(generation); return update;
    }
    /** 验收 PostgreSQL 实际可恢复的全文，不要求周期快照已经追平 durable 水位。 */
    com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot durableSnapshot(long id) {
        return new DocumentArchiveConfig().documentArchiveTransactions(ds).execute(status->{
            var state=mapper.snapshot(id,true,false);
            state.setPayload(snapshots.materializeDurable(id,state));
            state.setServerSeq(state.getDurableSeq());
            return state;
        });
    }
    Node node() throws Exception { return node(30); }
    Node node(long pollMs) throws Exception { var node=new Node(pollMs); nodes.add(node); return node; }
    Peer connect(Node node) throws Exception {
        String clientId=UUID.randomUUID().toString();
        return connect(node.port,10,clientId,clientId);
    }
    Peer connect(int port,long documentId,String clientId,String ticket) throws Exception {
        documentIds.add(documentId);
        var peer=new Peer(documentId,clientId); peers.add(peer);
        peer.ws=http.newWebSocketBuilder().header("Origin","http://localhost:5173")
                .buildAsync(URI.create("ws://127.0.0.1:"+port+"/realtime?ticket="+ticket),peer).get(5,TimeUnit.SECONDS);
        peer.send("JOIN",Map.of("documentId",Long.toString(documentId),"clientInstanceId",peer.clientId,"lastSeenServerSeq","0","schemaVersion",1,"recoveryAware",true));
        await(()->peer.messages.stream().anyMatch(m->"SYNC_READY".equals(m.path("type").asText())));
        return peer;
    }
    class Node {
        CoreDocumentAccessClient access=mock(CoreDocumentAccessClient.class);
        ConnectionRegistryServiceImpl registry=new ConnectionRegistryServiceImpl();
        ThreadPoolTaskExecutor workers=new DocumentUpdateLogConfig().documentUpdateSyncWorkers(4,16);
        ThreadPoolTaskExecutor writes=new DocumentUpdateLogConfig().documentUpdateWriteWorkers(4,16);
        DocumentRealtimeService pump;
        DocumentSessionServiceImpl sessions;
        RealtimeServer server;
        DocumentPresenceServiceImpl presence;
        ThreadPoolTaskExecutor presenceWorkers;
        int port;
        boolean stopped;
        Node(long pollMs) throws Exception {
            this(pollMs, false, 15000, 30000);
        }
        Node(long pollMs, boolean withPresence, long leaseMs, long heartbeatMs) throws Exception {
            when(access.check(anyLong(),anyLong(),anyLong(), org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer(call->{
                var current=new DocumentAccessDto();current.setDocumentId(call.getArgument(2));
                current.setWorkspaceId(7L);current.setRole("EDITOR");current.setPermissionVersion(20L);return current;
            });
            sessions=new DocumentSessionServiceImpl(access); workers.initialize(); writes.initialize();
            var broadcast=new DocumentUpdateBroadcastServiceImpl(sessions,3000);
            var sync=new DocumentUpdateSyncServiceImpl(content,broadcast,workers,8);
            pump=new DocumentRealtimeServiceImpl(content,sync,workers,writes,pollMs);
            ReflectionTestUtils.invokeMethod(pump,"start");
            server=new RealtimeServer(0,ticket->{
                var identity=WsTicketServiceTest.data();
                String[] parts=ticket.split("\\.",2);
                identity.setClientInstanceId(parts.length==2?parts[1]:ticket);
                if(parts.length==2) identity.setDocumentId(Long.parseLong(parts[0]));
                return identity;
            },"http://localhost:5173",sessions,new RealtimeMessageCodec(),registry);
            server.setContentService(pump);
            ReflectionTestUtils.setField(server,"heartbeatTimeoutMs",heartbeatMs);
            if(withPresence) {
                presenceWorkers=new DocumentUpdateLogConfig().documentPresenceWorkers();presenceWorkers.initialize();
                presence=new DocumentPresenceServiceImpl(redis,keys,presenceWorkers,100,leaseMs);
                ReflectionTestUtils.invokeMethod(presence,"start");server.setPresenceService(presence);
            }
            server.start();
            port=((InetSocketAddress)((Channel)ReflectionTestUtils.getField(server,"serverChannel")).localAddress()).getPort();
        }
        void stop() {
            if(stopped)return; stopped=true;
            if(presence!=null) ReflectionTestUtils.invokeMethod(presence,"stop");
            ReflectionTestUtils.invokeMethod(pump,"stop"); server.stop(); workers.shutdown(); writes.shutdown();
            if(presenceWorkers!=null) presenceWorkers.shutdown();
        }
    }
    static class Peer implements WebSocket.Listener {
        final String clientId;
        final long documentId;
        Peer(long documentId,String clientId) { this.documentId=documentId; this.clientId=clientId; }
        final List<JsonNode> messages=new CopyOnWriteArrayList<>();
        final List<Long> received=new CopyOnWriteArrayList<>();
        final List<byte[]> packets=new CopyOnWriteArrayList<>();
        final CompletableFuture<Integer> closed=new CompletableFuture<>();
        final ByteArrayOutputStream snapshot=new ByteArrayOutputStream(),binary=new ByteArrayOutputStream();
        final StringBuilder text=new StringBuilder();
        volatile long snapshotSeq;
        volatile java.util.function.BiConsumer<JsonNode,Long> textObserver=(message,time)->{};
        volatile java.util.function.BiConsumer<byte[],Long> binaryObserver=(message,time)->{};
        private CompletableFuture<?> writes=CompletableFuture.completedFuture(null);
        WebSocket ws;
        @Override public void onOpen(WebSocket ws) { this.ws=ws; ws.request(1); }
        @Override public CompletionStage<?> onText(WebSocket ws,CharSequence chunk,boolean last) {
            text.append(chunk);
            if(last) {
                JsonNode m=JSON.readTree(text.toString()); text.setLength(0); messages.add(m);
                textObserver.accept(m,System.nanoTime());
                if("SNAPSHOT_BEGIN".equals(m.path("type").asText())) snapshotSeq=Long.parseLong(m.path("data").path("serverSeq").asText());
                if("SNAPSHOT_CHUNK".equals(m.path("type").asText())) snapshot.writeBytes(Base64.getDecoder().decode(m.path("data").path("payload").asText()));
                if("SNAPSHOT_END".equals(m.path("type").asText())) send("APPLIED",Map.of("serverSeq",Long.toString(snapshotSeq)));
            }
            ws.request(1); return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<?> onBinary(WebSocket ws,ByteBuffer bytes,boolean last) {
            byte[] part=new byte[bytes.remaining()]; bytes.get(part); binary.writeBytes(part);
            if(last) {
                byte[] packet=binary.toByteArray();
                packets.add(packet);
                long seq=ByteBuffer.wrap(packet).getLong(24); binary.reset(); received.add(seq);
                binaryObserver.accept(packet,System.nanoTime());
                send("APPLIED",Map.of("serverSeq",Long.toString(seq)));
            }
            ws.request(1); return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<?> onClose(WebSocket ws,int code,String reason) {closed.complete(code);return CompletableFuture.completedFuture(null);}
        @Override public void onError(WebSocket ws,Throwable error) {closed.completeExceptionally(error);}
        synchronized void send(String type,Object data) {
            String message=JSON.writeValueAsString(Map.of("v","0.1","type",type,"requestId",UUID.randomUUID().toString(),"data",data));
            writes=writes.thenCompose(ignored->ws.sendText(message,true));
        }
        synchronized CompletableFuture<?> sendBinary(ByteBuffer frame) {
            writes=writes.thenCompose(ignored->ws.sendBinary(frame,true));
            return writes;
        }
        void update(long seq,byte[] payload) throws Exception {
            var id=UUID.fromString(clientId); var crc=new CRC32C();crc.update(payload);
            ByteBuffer frame=ByteBuffer.allocate(64+payload.length).putShort((short)0x4358).put((byte)0).put((byte)1)
                    .put((byte)1).put((byte)0).putShort((short)64).putLong(documentId).putLong(0).putLong(0)
                    .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).putLong(seq)
                    .putInt(payload.length).putInt((int)crc.getValue()).put(payload);
            frame.flip();sendBinary(frame).get(5,TimeUnit.SECONDS);
        }
        void awaitSequence(long seq) throws Exception {await(()->received.contains(seq)||snapshotSeq>=seq);}
    }
    static void await(BooleanSupplier condition) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
        while(!condition.getAsBoolean()&&System.nanoTime()<deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(),"Timed out awaiting asynchronous content state");
    }
}
