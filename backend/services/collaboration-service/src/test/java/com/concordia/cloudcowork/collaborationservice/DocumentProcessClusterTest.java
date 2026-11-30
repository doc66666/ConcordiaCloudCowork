package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32C;

import static com.concordia.cloudcowork.collaborationservice.DocumentContentClusterTest.JSON;
import static org.junit.jupiter.api.Assertions.*;

/** Two separate application JVMs, four documents, isolated data, one deliberately crashed child. */
@EnabledIfEnvironmentVariable(named="COLLAB_PROCESS_IT",matches="true")
class DocumentProcessClusterTest {
    private static final int EDITS=40;
    private final DocumentContentClusterTest fixture=new DocumentContentClusterTest();
    private final List<Child> children=new ArrayList<>();
    private final List<Document> documents=new ArrayList<>();
    private final Map<String,Object> report=new LinkedHashMap<>();
    private final Path directory=Path.of("target","process-cluster",fixture.scope).toAbsolutePath();
    private final Map<String,Long> starts=new ConcurrentHashMap<>();
    private final Map<Long,List<Long>> deliveries=new ConcurrentHashMap<>();
    private final List<Throwable> observations=new CopyOnWriteArrayList<>();

    private static class Document {
        long id;
        JsonNode corpus;
        DocumentContentClusterTest.Peer a,b;
        int initialEdits;
    }
    private static class Child {
        Process process;
        Path ready,log;
        int port;
    }

    @Test void independentNodesKeepDocumentsIsolatedAndRecoverAfterProcessCrash() throws Exception {
        Files.createDirectories(directory);
        report.put("status","RUNNING");report.put("startedAt",Instant.now().toString());
        report.put("scope",fixture.scope);
        report.put("parentPid",ProcessHandle.current().pid());
        report.put("environment",Map.of("os",System.getProperty("os.name"),"java",System.getProperty("java.version")));
        report.put("scenario",Map.of("documents",4,"initialConnections",8,"editsPerWriter",EDITS,
                "hotDocumentInitialEditsPerWriter",20,"coldDocumentInitialEditsPerWriter",5,
                "childHeapMiB",Boolean.getBoolean("cloud.conservative-jvm") ? 256 : 384,"childActiveProcessorCount",2));
        report.put("limitations",List.of("Separate application JVMs on one host; real shared Redis/PG/codec",
                "Controlled ticket/Core authorization; no gateway/Nacos/MQ or browser rendering load",
                "Closed-loop traffic; per-document delivery timings are diagnostic, not a capacity/SLA result",
                "Only the owned application child is killed; no Redis/PG/codec crash or storage HA claim",
                "Retry covers an accepted update replay, not an arbitrary network write with unknown acceptance"));
        writeReport();
        Throwable problem=null;
        try {
            fixture.setup();
            Child a=startChild("node-a"),b=startChild("node-b");
            awaitReady(a);awaitReady(b);
            assertNotEquals(a.process.pid(),b.process.pid());
            assertNotEquals(ProcessHandle.current().pid(),a.process.pid());
            assertNotEquals(ProcessHandle.current().pid(),b.process.pid());
            report.put("initialNodePids",List.of(a.process.pid(),b.process.pid()));
            phase("independent-nodes-ready");
            for(long id=10;id<=13;id++) {
                var document=new Document();document.id=id;document.initialEdits=id==10?20:5;
                document.corpus=generate(id);
                document.a=connect(a,id,UUID.randomUUID().toString());
                document.b=connect(b,id,UUID.randomUUID().toString());
                documents.add(document);
                deliveries.put(id,new CopyOnWriteArrayList<>());
                observeRemote(document,document.a,document.b);
                observeRemote(document,document.b,document.a);
            }
            // Prove a write in one document does not allocate sequences in another.
            send(documents.getFirst(),documents.getFirst().a,0,1);
            waitUntil(()->documents.getFirst().b.received.contains(1L),10,"initial cross-node delivery");
            for(long id=11;id<=13;id++) assertEquals(0L,fixture.logs.head(id),"Cross-document leakage");

            var jobs=new ArrayList<Callable<Void>>();
            for(var document:documents) {
                jobs.add(()->{write(document,document.a,0,document.id==10?2:1,document.initialEdits);return null;});
                jobs.add(()->{write(document,document.b,1,1,document.initialEdits);return null;});
            }
            parallel(jobs);
            for(var document:documents) {
                long target=2L*document.initialEdits;
                waitUntil(()->document.a.received.size()==target && document.b.received.size()==target,20,"initial delivery");
                verifyPackets(document,document.a,target);verifyPackets(document,document.b,target);
            }
            assertTrue(observations.isEmpty(),()->"Remote observer failed: "+observations);
            var perDocument=new LinkedHashMap<String,Object>();
            for(var document:documents) {
                assertEquals(document.initialEdits*2,deliveries.get(document.id).size());
                perDocument.put(Long.toString(document.id),distribution(deliveries.get(document.id)));
                document.a.binaryObserver=(packet,time)->{};
                document.b.binaryObserver=(packet,time)->{};
            }
            report.put("initialCrossNodeDeliveryMsByDocument",perDocument);
            phase("multi-document-delivery-verified");

            // Crash only a Process created above; never stop arbitrary Java processes or Docker services.
            long crashedPid=a.process.pid();
            a.process.destroyForcibly();assertTrue(a.process.waitFor(10,TimeUnit.SECONDS));
            report.put("crashedPid",crashedPid);phase("node-a-crashed");
            for(var document:documents) waitUntil(()->document.a.closed.isDone(),10,"crashed-node disconnect");
            jobs.clear();
            for(var document:documents)
                jobs.add(()->{write(document,document.b,1,document.initialEdits+1,EDITS);return null;});
            parallel(jobs);
            assertTrue(b.process.isAlive(),"Surviving node exited");

            long recoveryStart=System.nanoTime();
            for(var document:documents) {
                String identity=document.a.clientId;
                document.a=connect(b,document.id,identity);
                verifyPackets(document,document.a,document.initialEdits+EDITS);
                long before=fixture.logs.head(document.id);
                JsonNode receipt=send(document,document.a,0,document.initialEdits);
                assertEquals("DUPLICATE",receipt.path("status").asText());
                assertEquals(before,fixture.logs.head(document.id),"Replay allocated a new sequence");
            }
            report.put("reconnectAndReplayAllDocumentsMs",(System.nanoTime()-recoveryStart)/1_000_000.0);
            phase("reconnected-to-surviving-node-and-deduplicated");
            jobs.clear();
            for(var document:documents)
                jobs.add(()->{write(document,document.a,0,document.initialEdits+1,EDITS);return null;});
            parallel(jobs);
            for(var document:documents) {
                waitUntil(()->fixture.logs.archived(document.id)==2L*EDITS &&
                        hasReceived(document.a,2L*EDITS) && hasReceived(document.b,2L*EDITS),45,"final archive and delivery");
                verifyPackets(document,document.a,2L*EDITS);verifyPackets(document,document.b,2L*EDITS);
                var snapshot=fixture.durableSnapshot(document.id);
                assertEquals(2L*EDITS,snapshot.getServerSeq());
                assertEquals(document.corpus.path("expectedText").asText(),materialize(snapshot.getPayload()));
                assertEquals(2*EDITS,fixture.jdbc.queryForObject(
                        "SELECT count(*) FROM collaboration.document_update WHERE scope=? AND document_id=?",
                        Integer.class,fixture.scope,document.id));
                // Validate the actual snapshot + deltas delivered to each client, not just PG state.
                verifyClientText(document,document.a);verifyClientText(document,document.b);
            }
            phase("all-client-content-and-archives-verified");
            Child restarted=startChild("node-a-restarted");awaitReady(restarted);
            assertNotEquals(crashedPid,restarted.process.pid());
            for(var document:documents) {
                var peer=connect(restarted,document.id,UUID.randomUUID().toString());
                waitUntil(()->hasReceived(peer,2L*EDITS),45,"snapshot plus durable tail after restart");
                verifyClientText(document,peer);
                assertFalse(peer.closed.isDone());
            }
            report.put("crashedPid",crashedPid);report.put("restartedPid",restarted.process.pid());
            report.put("verifiedArchivedUpdates",4*2*EDITS);
            report.put("verifiedTextCharacters",4*2*EDITS*32);
            report.put("status","PASSED");
            phase("restarted-node-snapshots-verified");
        } catch(Exception | AssertionError error) {
            problem=error;report.put("status","FAILED");report.put("failureType",error.getClass().getSimpleName());
            throw error;
        } finally {
            try { cleanup();report.put("cleanupCompleted",true); }
            catch(Exception | AssertionError error) {
                report.put("status","FAILED");report.put("cleanupFailureType",error.getClass().getSimpleName());
                if(problem!=null) problem.addSuppressed(error); else throw error;
            } finally {
                report.put("finishedAt",Instant.now().toString());writeReport();
                System.out.println("Process cluster report: "+directory.resolve("report.json"));
            }
        }
    }

    private Child startChild(String name) throws Exception {
        var child=new Child();child.ready=directory.resolve(name+"-ready.json");child.log=directory.resolve(name+".log");
        Path args=directory.resolve(name+".args");
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        Files.writeString(args,String.join(System.lineSeparator(),(Boolean.getBoolean("cloud.conservative-jvm") ? "-Xmx256m" : "-Xmx384m"),
                (System.getProperty("cloud.mockito-agent", "").isBlank() ? "" : "-javaagent:" + quote(System.getProperty("cloud.mockito-agent"))),"-XX:ActiveProcessorCount=2",
                (Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:MaxDirectMemorySize=64m" : "-XX:MaxDirectMemorySize=128m"),(Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:MaxMetaspaceSize=160m" : "-XX:MaxMetaspaceSize=192m"),(Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:ReservedCodeCacheSize=48m" : "-XX:ReservedCodeCacheSize=64m"),"-XX:+ExitOnOutOfMemoryError","-cp",
                quote(classpath),ProcessCollaborationNode.class.getName(),fixture.scope,quote(child.ready.toString())));
        String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
        child.process=new ProcessBuilder(java,"@"+args).redirectErrorStream(true).redirectOutput(child.log.toFile()).start();
        children.add(child);return child;
    }
    private void awaitReady(Child child) throws Exception {
        waitUntil(()->{
            assertTrue(child.process.isAlive(),"Child exited; inspect "+child.log);
            return Files.exists(child.ready);
        },60,"child startup; inspect "+child.log);
        var ready=JSON.readTree(Files.readString(child.ready));
        assertEquals(child.process.pid(),ready.path("pid").asLong());assertEquals(fixture.scope,ready.path("scope").asText());
        child.port=ready.path("port").asInt();assertTrue(child.port>0);
    }
    private DocumentContentClusterTest.Peer connect(Child child,long document,String client) throws Exception {
        return fixture.connect(child.port,document,client,document+"."+client);
    }
    private JsonNode generate(long document) throws Exception {
        Path corpus=directory.resolve("corpus-"+document+".json");
        Process process=new ProcessBuilder(System.getProperty("benchmark.node","node"),
                "../yjs-codec/scripts/benchmark-updates.mjs","2",Integer.toString(EDITS),"32","d"+document)
                .redirectOutput(corpus.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertTrue(process.waitFor(15,TimeUnit.SECONDS));assertEquals(0,process.exitValue());
            return JSON.readTree(Files.readString(corpus));
        } finally { if(process.isAlive()) process.destroyForcibly(); }
    }
    private void observeRemote(Document document,DocumentContentClusterTest.Peer receiver,DocumentContentClusterTest.Peer source) {
        receiver.binaryObserver=(packet,now)->{
            try {
                var header=ByteBuffer.wrap(packet);
                String client=new UUID(header.getLong(32),header.getLong(40)).toString();
                if(!client.equals(source.clientId)) return;
                Long started=starts.get(key(document.id,client,header.getLong(48)));
                assertNotNull(started);deliveries.get(document.id).add(now-started);
            } catch(RuntimeException | AssertionError error) { observations.add(error); }
        };
    }
    private void write(Document document,DocumentContentClusterTest.Peer peer,int writer,int from,int to) throws Exception {
        for(int sequence=from;sequence<=to;sequence++) {
            assertEquals("APPENDED",send(document,peer,writer,sequence).path("status").asText());
            Thread.sleep(document.id==10?5:50);
        }
    }
    private JsonNode send(Document document,DocumentContentClusterTest.Peer peer,int writer,int sequence) throws Exception {
        assertFalse(peer.closed.isDone(),"Connection closed before send");
        var result=new CompletableFuture<JsonNode>();
        peer.textObserver=(message,now)->{
            if("ERROR".equals(message.path("type").asText())) result.completeExceptionally(new AssertionError(message.toString()));
            if("UPDATE_RECEIVED".equals(message.path("type").asText()) && message.path("data").path("clientSeq").asLong()==sequence)
                result.complete(message.path("data"));
        };
        starts.put(key(document.id,peer.clientId,sequence),System.nanoTime());
        peer.update(sequence,payload(document,writer,sequence));
        return result.get(10,TimeUnit.SECONDS);
    }
    private byte[] payload(Document document,int writer,long sequence) {
        return Base64.getDecoder().decode(document.corpus.path("updates").get(writer).get(Math.toIntExact(sequence-1)).asText());
    }
    private void verifyPackets(Document document,DocumentContentClusterTest.Peer peer,long head) {
        assertEquals(java.util.stream.LongStream.rangeClosed(peer.snapshotSeq+1,head).boxed().toList(),peer.received);
        for(byte[] packet:peer.packets) {
            ByteBuffer header=ByteBuffer.wrap(packet);assertTrue(packet.length>=64);
            assertEquals(0x4358,Short.toUnsignedInt(header.getShort(0)));assertEquals(2,packet[4]);
            assertEquals(document.id,header.getLong(8),"Wrong-document broadcast");
            String client=new UUID(header.getLong(32),header.getLong(40)).toString();
            int writer=client.equals(document.a.clientId)?0:1;
            assertTrue(client.equals(document.a.clientId)||client.equals(document.b.clientId));
            byte[] data=Arrays.copyOfRange(packet,64,packet.length);
            CRC32C crc=new CRC32C();crc.update(data);assertEquals((int)crc.getValue(),header.getInt(60));
            assertEquals(data.length,header.getInt(56));assertArrayEquals(payload(document,writer,header.getLong(48)),data);
        }
        assertFalse(peer.closed.isDone(),"Unexpected peer close");
        assertTrue(peer.messages.stream().noneMatch(m->"ERROR".equals(m.path("type").asText())));
    }
    private void verifyClientText(Document document,DocumentContentClusterTest.Peer peer) throws Exception {
        byte[] snapshot=peer.snapshot.toByteArray();
        for(int offset=0;offset<peer.packets.size();offset+=8) {
            var updates=peer.packets.subList(offset,Math.min(offset+8,peer.packets.size())).stream()
                    .map(packet->Arrays.copyOfRange(packet,64,packet.length)).toList();
            snapshot=fixture.codec.merge(snapshot,updates);
        }
        assertEquals(document.corpus.path("expectedText").asText(),materialize(snapshot));
    }
    private String materialize(byte[] snapshot) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:18090/materialize")).timeout(Duration.ofSeconds(5))
                .header("Content-Type","application/json").header("X-Codec-Token","local-codec-development-token")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "snapshot",Base64.getEncoder().encodeToString(snapshot),"updates",List.of())))).build();
        var response=fixture.http.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());return JSON.readTree(response.body()).path("text").asText();
    }
    private static boolean hasReceived(DocumentContentClusterTest.Peer peer,long head) {
        return peer.snapshotSeq>=head || peer.received.contains(head);
    }
    private static String key(long document,String client,long sequence) {return document+":"+client+":"+sequence;}
    private static String quote(String value) {return "\""+value.replace("\\","\\\\").replace("\"","\\\"")+"\"";}
    private static void waitUntil(BooleanSupplier condition,int seconds,String description) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        while(!condition.getAsBoolean() && System.nanoTime()<deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(),"Timed out: "+description);
    }
    private static void parallel(List<Callable<Void>> tasks) throws Exception {
        try(var workers=Executors.newFixedThreadPool(8)) {
            var futures=workers.invokeAll(tasks,90,TimeUnit.SECONDS);
            for(var future:futures) future.get();
        }
    }
    private static Map<String,Object> distribution(List<Long> values) {
        long[] sorted=values.stream().mapToLong(Long::longValue).sorted().toArray();
        assertTrue(sorted.length>0);
        return Map.of("samples",sorted.length,"p50",sorted[(int)Math.ceil(sorted.length*.5)-1]/1e6,
                "p95",sorted[(int)Math.ceil(sorted.length*.95)-1]/1e6,"max",sorted[sorted.length-1]/1e6);
    }
    private void cleanup() throws Exception {
        var failures=new ArrayList<Exception>();
        for(var child:children) try {
            if(child.process.isAlive()) {
                child.process.getOutputStream().close();
                if(!child.process.waitFor(10,TimeUnit.SECONDS)) {
                    child.process.destroyForcibly();
                    if(!child.process.waitFor(10,TimeUnit.SECONDS)) throw new IllegalStateException("Child still alive: "+child.process.pid());
                }
            }
        } catch(Exception error) { failures.add(error); }
        // Never delete test data while an owned child could still write to that scope.
        if(children.stream().noneMatch(child->child.process.isAlive())) fixture.cleanup();
        else failures.add(new IllegalStateException("Test data retained because a child is still alive"));
        if(!failures.isEmpty()) { var error=new Exception("Process cleanup failed");failures.forEach(error::addSuppressed);throw error; }
    }
    private void writeReport() throws Exception { Files.writeString(directory.resolve("report.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report)); }
    private void phase(String phase) throws Exception {report.put("phase",phase);writeReport();}
}
