package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.config.DocumentArchiveConfig;
import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

@EnabledIfEnvironmentVariable(named="COLLAB_CONTENT_IT",matches="true")
class DocumentDeletionIntegrationTest {
    final DocumentContentClusterTest f=new DocumentContentClusterTest();
    final List<DocumentDeletionServiceImpl> services=new ArrayList<>();
    @BeforeEach void setup(){f.setup();}
    @AfterEach void cleanup(){services.forEach(s->ReflectionTestUtils.invokeMethod(s,"stop"));f.cleanup();}
    DocumentDeletionServiceImpl service(DocumentUpdateLogService logs,DocumentSessionService sessions) {
        var service=new DocumentDeletionServiceImpl(f.mapper,logs,sessions,
                new DocumentArchiveConfig().documentArchiveTransactions(f.ds),ForkJoinPool.commonPool());
        services.add(service);return service;
    }
    ClientUpdateDto update(long seq,String generation) {
        var update=new ClientUpdateDto();update.setDocumentId(10);update.setClientInstanceId("b52fd485-2274-466a-b889-6e0e88333512");
        update.setClientSeq(seq);update.setGeneration(generation);update.setPayload(new byte[]{0,0});return update;
    }

    @Test
    @Timeout(90)
    @EnabledIfEnvironmentVariable(named="PERMISSION_MQ_TEST_ENDPOINTS",matches=".+")
    void realMqDeliversDeletionToBothGroupsAndBackgroundCleanupCompletes() throws Exception {
        String topic=System.getenv("PERMISSION_MQ_TEST_TOPIC");
        assertNotNull(topic);assertTrue(topic.startsWith("ccw_permission_test_"));
        var a=f.node();var b=f.node();var alice=f.connect(a);var bob=f.connect(b);
        var otherId=UUID.randomUUID().toString();var other=f.connect(b.port,11,otherId,"11."+otherId);
        alice.update(1,DocumentContentClusterTest.ALPHA);alice.awaitSequence(1);bob.awaitSequence(1);
        f.archive.archiveOnce(10);
        var handledA=new java.util.concurrent.atomic.AtomicInteger();
        var handledB=new java.util.concurrent.atomic.AtomicInteger();
        var deletionA=service(f.logs,a.sessions);var deletionB=service(f.logs,b.sessions);
        ReflectionTestUtils.invokeMethod(deletionA,"start");ReflectionTestUtils.invokeMethod(deletionB,"start");
        try(var consumerA=consumer(a,deletionA,System.getenv("PERMISSION_MQ_TEST_GROUP_A"),topic,handledA);
            var consumerB=consumer(b,deletionB,System.getenv("PERMISSION_MQ_TEST_GROUP_B"),topic,handledB)) {
            var provider=consumerA.getBean(org.apache.rocketmq.client.apis.ClientServiceProvider.class);
            try(var producer=provider.newProducerBuilder().setClientConfiguration(
                    consumerA.getBean(org.apache.rocketmq.client.apis.ClientConfiguration.class)).setTopics(topic).build()) {
                String eventId=UUID.randomUUID().toString();
                byte[] payload=DocumentContentClusterTest.JSON.writeValueAsBytes(Map.of("eventId",eventId,
                        "eventType","DOCUMENT_DELETED","workspaceId",7,"documentId",10,"createdAt",java.time.Instant.now().toString()));
                for(int i=0;i<2;i++) producer.send(provider.newMessageBuilder().setTopic(topic)
                        .setTag("DOCUMENT_DELETED").setKeys(eventId).setBody(payload).build());
                assertEquals(4403,alice.closed.get(10,TimeUnit.SECONDS));assertEquals(4403,bob.closed.get(10,TimeUnit.SECONDS));
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
                while((handledA.get()<2 || handledB.get()<2 || !cleaned()) && System.nanoTime()<deadline) Thread.sleep(25);
                assertTrue(handledA.get()>=2);assertTrue(handledB.get()>=2);assertTrue(cleaned());assertEquals(0,count());
                other.update(1,DocumentContentClusterTest.BETA);other.awaitSequence(1);assertFalse(other.closed.isDone());
                assertThrows(RealtimeRequestException.class,()->f.content.initialize(10));
                System.out.println("DOCUMENT_DELETE_MQ_VERIFIED two_groups=true duplicate=true background_cleanup=true");
            }
        }
    }
    org.springframework.context.annotation.AnnotationConfigApplicationContext consumer(
            DocumentContentClusterTest.Node node,DocumentDeletionService deletion,String group,String topic,
            java.util.concurrent.atomic.AtomicInteger handled) {
        assertNotNull(group);assertTrue(group.startsWith("ccw_permission_test_"));
        var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("deletion-mq",Map.of(
                "app.rocketmq.enabled","true","app.rocketmq.endpoints",System.getenv("PERMISSION_MQ_TEST_ENDPOINTS"),
                "app.rocketmq.topic",topic,"app.rocketmq.consumer-group",group,"app.rocketmq.tls-enabled","false")));
        context.registerBean(tools.jackson.databind.ObjectMapper.class,()->DocumentContentClusterTest.JSON);
        var delegate=new PermissionInvalidationServiceImpl(node.registry);
        ReflectionTestUtils.setField(delegate,"documentDeletions",deletion);
        context.registerBean(PermissionInvalidationService.class,()->event->delegate.invalidate(event)
                .whenComplete((ignored,failure)->{if(failure==null)handled.incrementAndGet();}));
        context.register(com.concordia.cloudcowork.collaborationservice.config.RocketMqConsumerConfig.class);
        try {context.refresh();return context;}catch(RuntimeException failure){context.close();throw failure;}
    }
    @Test void fencesBothNodesPreservesOtherDocumentAndCannotReinitializeAfterRedisLoss() throws Exception {
        var a=f.node();var b=f.node();var alice=f.connect(a);var bob=f.connect(b);
        String otherId=UUID.randomUUID().toString();
        var other=f.connect(b.port,11,otherId,"11."+otherId);
        alice.update(1,DocumentContentClusterTest.ALPHA);alice.awaitSequence(1);bob.awaitSequence(1);
        f.archive.archiveOnce(10);
        String oldGeneration=f.logs.generation(10);
        var delete=service(f.logs,a.sessions);
        delete.delete(10).get(5,TimeUnit.SECONDS);
        assertEquals(4403,alice.closed.get(5,TimeUnit.SECONDS));
        // B 未收到本机通知也会从共享禁写代次发现删除，关闭它自己的 socket。
        assertEquals(4403,bob.closed.get(5,TimeUnit.SECONDS));
        assertThrows(RealtimeRequestException.class,()->f.logs.append(update(2,oldGeneration)));
        assertThrows(RealtimeRequestException.class,()->f.content.initialize(10));
        other.update(1,DocumentContentClusterTest.BETA);other.awaitSequence(1);assertFalse(other.closed.isDone());
        delete.cleanupOnce(10);delete.delete(10).get(5,TimeUnit.SECONDS);delete.cleanupOnce(10);
        assertEquals(0,count());assertTrue(cleaned());assertArrayEquals(new byte[]{0,0},f.mapper.snapshot(10,false,false).getPayload());
        f.archive.archiveOnce(10);assertNull(f.logs.head(10));
        f.redis.delete(f.keys.generation(10));
        assertThrows(RealtimeRequestException.class,()->f.content.initialize(10));assertNull(f.logs.head(10));
        assertThrows(RealtimeRequestException.class,()->f.logs.append(update(3,oldGeneration)));
    }
    @Test void updateValidatedBeforeDeletionCannotAppendAfterFence() throws Exception {
        String generation=f.content.initialize(10).getGeneration();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var codec=mock(YjsCodecClient.class);
        doAnswer(call->{entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));return null;}).when(codec).validate(any());
        var content=new DocumentContentServiceImpl(f.logs,f.archive,codec);
        var pending=CompletableFuture.supplyAsync(()->content.append(update(1,generation)));
        try {
            assertTrue(entered.await(3,TimeUnit.SECONDS));
            service(f.logs,mock(DocumentSessionService.class)).delete(10).get(5,TimeUnit.SECONDS);
        } finally {release.countDown();}
        assertInstanceOf(RealtimeRequestException.class,assertThrows(ExecutionException.class,()->pending.get(5,TimeUnit.SECONDS)).getCause());
        assertNull(f.logs.head(10));assertEquals(0,count());
    }
    @Test void cleanupSurvivesRedisFailureAndRunsInBoundedIdempotentBatches() throws Exception {
        String generation=f.content.initialize(10).getGeneration();
        for(int i=1;i<=270;i++) f.logs.append(update(i,generation));
        while(f.logs.archived(10)<270) f.archive.archiveOnce(10);
        var unavailable=mock(DocumentUpdateLogService.class,delegatesTo(f.logs));
        doThrow(new IllegalStateException("Redis unavailable")).when(unavailable).deleteDocument(10);
        var failed=service(unavailable,mock(DocumentSessionService.class));
        assertThrows(ExecutionException.class,()->failed.delete(10).get(5,TimeUnit.SECONDS));
        assertTrue(f.mapper.snapshot(10,false,false).isDeleted());assertFalse(cleaned());
        assertThrows(RealtimeRequestException.class,()->f.content.initialize(10));
        assertThrows(IllegalStateException.class,()->failed.cleanupOnce(10));assertEquals(270,count());
        // 新服务实例重启后，直接扫描 PG 中持久化的未完成清理，不依赖旧 JVM 内存。
        assertTrue(f.mapper.pendingCleanup().contains(10L));
        var restarted=service(f.logs,mock(DocumentSessionService.class));
        restarted.cleanupOnce(10);assertEquals(14,count());assertFalse(cleaned());
        restarted.cleanupOnce(10);assertEquals(0,count());assertTrue(cleaned());
        restarted.cleanupOnce(10);assertEquals(0,count());
    }
    @Test void inFlightInitializationAndDeletionSerializeOnSamePostgresRow() throws Exception {
        f.content.initialize(10);
        var locked=new CountDownLatch(1);var release=new CountDownLatch(1);
        var tx=new DocumentArchiveConfig().documentArchiveTransactions(f.ds);
        var initialization=CompletableFuture.supplyAsync(()->tx.execute(status->{
            f.mapper.snapshot(10,true,false);locked.countDown();
            try {assertTrue(release.await(5,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}
            return f.content.initialize(10);
        }));
        assertTrue(locked.await(3,TimeUnit.SECONDS));
        var deletion=service(f.logs,mock(DocumentSessionService.class)).delete(10);
        try {assertThrows(TimeoutException.class,()->deletion.get(100,TimeUnit.MILLISECONDS));}
        finally {release.countDown();}
        assertNotNull(initialization.get(5,TimeUnit.SECONDS));deletion.get(5,TimeUnit.SECONDS);
        assertTrue(f.mapper.snapshot(10,false,false).isDeleted());assertNull(f.logs.head(10));
        assertThrows(RealtimeRequestException.class,()->f.content.initialize(10));
    }
    int count(){return f.jdbc.queryForObject("SELECT count(*) FROM collaboration.document_update WHERE scope=? AND document_id=10",Integer.class,f.scope);}
    boolean cleaned(){return f.jdbc.queryForObject("SELECT cleanup_completed FROM collaboration.document_state WHERE scope=? AND document_id=10",Boolean.class,f.scope);}
}
