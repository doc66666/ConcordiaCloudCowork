package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentAccessClient;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.server.RealtimeServer;
import com.concordia.cloudcowork.collaborationservice.service.WsTicketService;
import io.netty.channel.Channel;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.Map;
import java.util.UUID;
import static org.mockito.Mockito.*;

/** Test-classpath ONLY. Never packaged in the application JAR or enabled by a production profile. */
public final class ProcessCollaborationNode {
    public static void main(String[] args) throws Exception {
        boolean load = args.length == 3 && "load".equals(args[2]);
        if((args.length!=2 && !load) || !args[0].matches("it-[a-z0-9-]{1,29}"))
            throw new IllegalArgumentException("Expected isolated test scope and ready file");
        try(var context=new SpringApplicationBuilder(CollaborationServiceApplication.class, ControlledIdentity.class)
                .web(load ? WebApplicationType.SERVLET : WebApplicationType.NONE).run(
                        "--spring.profiles.active=" + (load ? "realtime-dev,observability" : "realtime-dev"),
                        "--server.port=0", "--server.address=127.0.0.1",
                        "--management.server.port=0", "--management.server.address=127.0.0.1",
                        "--app.realtime.port="+Integer.getInteger("load.port",0),
                        "--spring.cloud.nacos.discovery.enabled=false", "--app.rocketmq.enabled=false",
                        "--app.document-log.enabled=true", "--app.document-log.scope="+args[0],
                        "--app.document-log.wakeup-enabled="+Boolean.getBoolean("load.wakeup"),
                        "--app.document-log.wakeup-coalesce-ms="+Long.getLong("load.wakeup-coalesce-ms",10),
                        "--app.document-log.poll-interval-ms=100", "--app.document-log.sync-worker-count=4",
                        "--app.document-log.write-worker-count=4", "--app.document-log.write-queue-capacity="+Integer.getInteger("load.write-queue",64),
                        "--app.document-log.sync-queue-capacity=16", "--app.document-log.sync-max-in-flight=8",
                        "--app.document-log.sync-max-batches-per-round=8", "--app.document-log.sync-round-budget-ms=50",
                        "--app.document-log.archive-interval-ms="+Long.getLong("load.archive-interval-ms",1000), "--app.document-log.archive-catchup-interval-ms=100",
                        "--app.document-log.archive-max-batches-per-document=8",
                        "--app.document-log.archive-batch-size=" + Integer.getInteger("load.archive-batch-size", 32),
                        "--app.document-log.redis.host=localhost", "--app.document-log.redis.port=16380",
                        "--app.document-log.redis.password=123456",
                        "--app.document-log.postgres.url=jdbc:postgresql://localhost:15433/collaboration?socketTimeout=15",
                        "--app.document-log.postgres.username=collab_app", "--app.document-log.postgres.password=123456",
                        "--app.document-log.codec.url=http://localhost:18090",
                        "--app.document-log.codec.token=local-codec-development-token")) {
            Channel channel=(Channel)ReflectionTestUtils.getField(context.getBean(RealtimeServer.class),"serverChannel");
            int port=((InetSocketAddress)channel.localAddress()).getPort();
            Path ready=Path.of(args[1]);
            Path temporary=ready.resolveSibling(ready.getFileName()+".tmp");
            var info = new java.util.LinkedHashMap<String,Object>();
            info.put("pid",ProcessHandle.current().pid()); info.put("port",port); info.put("scope",args[0]);
            var environment = context.getEnvironment();
            info.put("configuration", Map.of(
                    "wakeupEnabled", Boolean.getBoolean("load.wakeup"),
                    "codecTransport", "apache-httpclient5", "syncWorkers", 4, "writeWorkers", 4,
                    "pollIntervalMs", 100,"writeQueueCapacity",Integer.getInteger("load.write-queue",64),
                    "injectedFirstCodecDelayMs",Long.getLong("load.codec-first-delay-ms",0),
                    "archiveBatchSize", environment.getProperty("app.document-log.archive-batch-size", Integer.class),
                    "archiveMaxBatchBytes", environment.getProperty("app.document-log.archive-max-batch-bytes", Integer.class)));
            if (load) info.put("managementPort",context.getEnvironment().getProperty("local.management.port",Integer.class));
            Files.writeString(temporary,DocumentContentClusterTest.JSON.writeValueAsString(info));
            Files.move(temporary,ready,StandardCopyOption.ATOMIC_MOVE);
            // Parent closes stdin on normal cleanup; the crash scenario destroys only its own child Process.
            while(System.in.read()!=-1) { }
            LoadTimeline.save(ready);
        }
    }

    @TestConfiguration(proxyBeanMethods=false)
    static class ControlledIdentity {
        @Bean @Primary com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics measuredWorkers(
                io.micrometer.core.instrument.MeterRegistry registry) {
            return new com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics(registry) {
                @Override public void workers(Worker kind, org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor, int capacity) {
                    super.workers(kind,executor,capacity);
                    if(!Boolean.getBoolean("load.trace")) return;
                    executor.setTaskDecorator(task -> {
                        long submitted=System.nanoTime();
                        LoadTimeline.event(kind+"_submit",submitted,executor.getQueueSize(),executor.getActiveCount());
                        return () -> {
                            LoadTimeline.event(kind+"_wait",submitted,executor.getQueueSize(),executor.getActiveCount());
                            long started=System.nanoTime();
                            try { task.run(); } finally { LoadTimeline.event(kind+"_run",started,executor.getQueueSize(),executor.getActiveCount()); }
                        };
                    });
                }
            };
        }
        @Bean @Primary com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateLogService measuredLog(
                @org.springframework.beans.factory.annotation.Qualifier("documentLogRedisTemplate") org.springframework.data.redis.core.RedisTemplate<String,byte[]> redis,
                @org.springframework.beans.factory.annotation.Qualifier("appendDocumentUpdateScript") org.springframework.data.redis.core.script.DefaultRedisScript<java.util.List> script,
                com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys keys) {
            return new com.concordia.cloudcowork.collaborationservice.service.impl.DocumentUpdateLogServiceImpl(redis,script,keys) {
                @Override public com.concordia.cloudcowork.collaborationservice.model.dto.DocumentUpdateAppendResultDto append(
                        com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto update) {
                    return LoadTimeline.measure("redis_append",()->super.append(update));
                }
            };
        }
        /** Real SQL, same datasource/transaction manager; diagnostic timings only. */
        @Bean @Primary com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper measuredStore(
                @org.springframework.beans.factory.annotation.Qualifier("documentArchiveJdbc") org.springframework.jdbc.core.JdbcTemplate jdbc,
                @org.springframework.beans.factory.annotation.Value("${app.document-log.scope}") String scope,
                io.micrometer.core.instrument.MeterRegistry registry) {
            var save = registry.timer("ccw.load.store", "operation", "save");
            var snapshot = registry.timer("ccw.load.store", "operation", "snapshot");
            var defer = registry.timer("ccw.load.store", "operation", "defer");
            return new com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper(jdbc, scope) {
                @Override public void saveUpdates(long id, java.util.List<com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto> updates) {
                    save.record(() -> super.saveUpdates(id, updates));
                }
                @Override public com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot metadata(long id,boolean lock,boolean skipLocked) {
                    return registry.timer("ccw.load.store","operation","metadata").record(()->super.metadata(id,lock,skipLocked));
                }
                @Override public boolean saveSnapshot(long id,long expected,String recovery,long seq,byte[] payload,long delay) {
                    return registry.timer("ccw.load.store","operation","save_snapshot")
                            .record(()->super.saveSnapshot(id,expected,recovery,seq,payload,delay));
                }
                @Override public com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot snapshot(long id, boolean lock, boolean skipLocked) {
                    return snapshot.record(() -> super.snapshot(id, lock, skipLocked));
                }
                @Override public void defer(long id, long delayMs) { defer.record(() -> super.defer(id, delayMs)); }
            };
        }
        /** Test-only timing of the real codec RPC, to separate it from Redis append cost. */
        @Bean @Primary com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient measuredCodec(
                io.micrometer.core.instrument.MeterRegistry registry) {
            var validate = registry.timer("ccw.load.codec", "operation", "validate");
            var merge = registry.timer("ccw.load.codec", "operation", "merge");
            return new com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient(
                    "http://localhost:18090", "local-codec-development-token") {
                final java.util.concurrent.atomic.AtomicInteger validations=new java.util.concurrent.atomic.AtomicInteger();
                @Override public void validate(byte[] update) { validate.record(() -> LoadTimeline.measure("codec_validate",()->{
                    // Deterministic, test-only dependency-tail injection; normal RPC still executes.
                    if(validations.incrementAndGet()<=4 && Long.getLong("load.codec-first-delay-ms",0)>0) {
                        try { Thread.sleep(Long.getLong("load.codec-first-delay-ms",0)); }
                        catch(InterruptedException e) { Thread.currentThread().interrupt();throw new IllegalStateException(e); }
                    }
                    super.validate(update);return null;
                })); }
                @Override public byte[] merge(byte[] snapshot, java.util.List<byte[]> updates) {
                    return merge.record(() -> super.merge(snapshot, updates));
                }
                @Override public byte[] mergeSnapshots(byte[] snapshot,byte[] delta) {
                    return registry.timer("ccw.load.codec","operation","merge_snapshots")
                            .record(()->super.mergeSnapshots(snapshot,delta));
                }
            };
        }
        @Bean @Primary WsTicketService processTestTickets() {
            return ticket->{
                String[] parts=ticket.split("\\.",2);
                long document=Long.parseLong(parts[0]);
                UUID.fromString(parts[1]);
                if(document<10 || document>4096) throw new IllegalArgumentException("Only isolated test documents allowed");
                var identity=WsTicketServiceTest.data();
                identity.setDocumentId(document);identity.setClientInstanceId(parts[1]);
                return identity;
            };
        }
        @Bean @Primary CoreDocumentAccessClient processTestAccess() {
            var access=mock(CoreDocumentAccessClient.class);
            when(access.check(anyLong(),anyLong(),anyLong(), org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer(call->{
                var allowed=new DocumentAccessDto();
                allowed.setDocumentId(call.getArgument(2));allowed.setWorkspaceId(call.getArgument(1));
                allowed.setRole("EDITOR");allowed.setPermissionVersion(20L);
                return allowed;
            });
            return access;
        }
    }
}
