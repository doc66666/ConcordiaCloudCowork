package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static com.concordia.cloudcowork.collaborationservice.DocumentContentClusterTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real proxy + two owned JVMs. Failure/recovery correctness, not a latency or capacity benchmark. */
@EnabledIfEnvironmentVariable(named="COLLAB_AFFINITY_IT",matches="true")
class DocumentAffinityFailureTest {
    final DocumentContentClusterTest fixture=new DocumentContentClusterTest();
    final List<Process> processes=new ArrayList<>();
    final Path directory=Path.of("target","affinity-failure",fixture.scope).toAbsolutePath();
    final Map<String,Object> report=new LinkedHashMap<>();
    int routerPort;
    record Node(Process process,int port) { }

    @Test void failoverRejoinSplitPlacementAndLostHintsPreserveContent() throws Exception {
        Files.createDirectories(directory);report.put("scope",fixture.scope);report.put("status","RUNNING");
        report.put("startedAt",Instant.now().toString());
        try {
            fixture.setup();
            var a=startNode("a",0);var b=startNode("b",0);
            startRouter(a,b);
            String aliceId=UUID.randomUUID().toString(),bobId=UUID.randomUUID().toString();
            var alice=connect(aliceId);var bob=connect(bobId);
            assertEquals(List.of(0,0),JSON.convertValue(routerState().path("routes").path("10"),List.class));
            alice.update(1,ALPHA);bob.awaitSequence(1);alice.awaitSequence(1);
            bob.update(1,BETA);alice.awaitSequence(2);bob.awaitSequence(2);
            assertEquals(0,fixture.logs.archived(10),"This fault must exercise Redis-only accepted updates, not just PG replay");
            report.put("headBeforeCrash",fixture.logs.head(10));report.put("archivedBeforeCrash",fixture.logs.archived(10));
            long started=System.nanoTime();
            a.process.destroyForcibly();assertTrue(a.process.waitFor(10,TimeUnit.SECONDS));
            waitUntil(()->alice.closed.isDone() && bob.closed.isDone(),10);
            waitUntil(()->!routerState().path("alive").get(0).asBoolean(),10);
            var recoveredAlice=connect(aliceId);var recoveredBob=connect(bobId);
            recoveredAlice.awaitSequence(2);recoveredBob.awaitSequence(2);
            report.put("crashDetectionAndRejoinMs",(System.nanoTime()-started)/1e6);
            assertEquals(1,routerState().path("routes").path("10").get(2).asInt());
            recoveredAlice.update(1,ALPHA);
            waitUntil(()->recoveredAlice.messages.stream().anyMatch(m->"DUPLICATE".equals(m.path("data").path("status").asText())),10);
            assertEquals(2,fixture.logs.head(10));
            recoveredAlice.update(2,new byte[]{0,0});recoveredBob.awaitSequence(3);recoveredAlice.awaitSequence(3);

            // Same address re-enters the static routing table. Existing sockets stay on B; new sockets use A.
            var restarted=startNode("a-restarted",a.port);
            assertNotEquals(a.process.pid(),restarted.process.pid());
            waitUntil(()->routerState().path("alive").get(0).asBoolean(),10);
            var newcomer=connect(UUID.randomUUID().toString());newcomer.awaitSequence(3);
            assertEquals(0,routerState().path("routes").path("10").get(4).asInt());
            recoveredAlice.update(3,BANG);
            newcomer.awaitSequence(4);recoveredAlice.awaitSequence(4);recoveredBob.awaitSequence(4);

            // Inject one committed update without emitting either local or Redis notification.
            // Every JVM must discover it via the periodic cursor fallback.
            var silent=new ClientUpdateDto();silent.setDocumentId(10);silent.setClientInstanceId(UUID.randomUUID().toString());
            silent.setClientSeq(1);silent.setPayload(new byte[]{0,0});silent.setGeneration(fixture.logs.generation(10));
            fixture.content.append(silent);
            newcomer.awaitSequence(5);recoveredAlice.awaitSequence(5);recoveredBob.awaitSequence(5);
            assertEquals(0,fixture.logs.archived(10));
            fixture.archive.archiveOnce(10); // Explicit checkpoint after the fault; background durability is tested by the load matrix.
            waitUntil(()->fixture.logs.archived(10)==5,30);
            byte[] expected=fixture.codec.merge(new byte[]{0,0},List.of(ALPHA,BETA,BANG));
            String expectedText=materialize(expected);
            for(var peer:List.of(recoveredAlice,recoveredBob,newcomer)) {
                byte[] state=fixture.codec.merge(peer.snapshot.toByteArray(),peer.packets.stream().map(p->Arrays.copyOfRange(p,64,p.length)).toList());
                assertEquals(expectedText,materialize(state));
                assertFalse(peer.closed.isDone());
                assertEquals(java.util.stream.LongStream.rangeClosed(peer.snapshotSeq+1,5).boxed().toList(),peer.received);
                assertTrue(peer.messages.stream().noneMatch(m->"ERROR".equals(m.path("type").asText())));
            }
            assertEquals(expectedText,materialize(fixture.durableSnapshot(10).getPayload()));
            assertEquals(5,fixture.jdbc.queryForObject("SELECT count(*) FROM collaboration.document_update WHERE scope=? AND document_id=10",Integer.class,fixture.scope));
            report.put("verified",List.of("same-document affinity","owned JVM crash","fallback to survivor","duplicate retry",
                    "write on survivor","old/new owner coexistence","cross-node updates after rejoin","missed-hint polling recovery",
                    "all receiver text","PG snapshot plus durable tail and raw rows"));
            report.put("routing",routerState());report.put("verifiedUpdates",5);report.put("status","PASSED");
            report.put("archiveMode","Initial background archive delayed 60s; explicit checkpoint after failover and split placement");
        } catch(Exception|AssertionError error) {report.put("status","FAILED");report.put("failure",error.toString());throw error;}
        finally {
            for(var p:processes) if(p.isAlive()) {p.getOutputStream().close();if(!p.waitFor(10,TimeUnit.SECONDS)) {p.destroyForcibly();p.waitFor(10,TimeUnit.SECONDS);}}
            boolean stopped=processes.stream().noneMatch(Process::isAlive);
            if(stopped) fixture.cleanup();
            report.put("cleanupCompleted",stopped);report.put("finishedAt",Instant.now().toString());
            Files.writeString(directory.resolve("report.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            assertTrue(stopped);System.out.println("Affinity failure report: "+directory);
        }
    }
    Node startNode(String name,int port) throws Exception {
        Path args=directory.resolve(name+".args"),ready=directory.resolve(name+"-ready.json");
        Files.writeString(args,String.join(System.lineSeparator(),(Boolean.getBoolean("cloud.conservative-jvm") ? "-Xmx256m" : "-Xmx384m"),
                (System.getProperty("cloud.mockito-agent", "").isBlank() ? "" : "-javaagent:" + quote(System.getProperty("cloud.mockito-agent"))),"-XX:ActiveProcessorCount=2",
                (Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:MaxDirectMemorySize=64m" : "-XX:MaxDirectMemorySize=128m"),(Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:MaxMetaspaceSize=160m" : "-XX:MaxMetaspaceSize=192m"),(Boolean.getBoolean("cloud.conservative-jvm") ? "-XX:ReservedCodeCacheSize=48m" : "-XX:ReservedCodeCacheSize=64m"),"-XX:+ExitOnOutOfMemoryError",
                "-Dload.wakeup=true","-Dload.archive-interval-ms=60000","-Dload.port="+port,"-cp",quote(System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"))),
                ProcessCollaborationNode.class.getName(),fixture.scope,quote(ready.toString())));
        Process p=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),"@"+args)
                .redirectErrorStream(true).redirectOutput(directory.resolve(name+".log").toFile()).start();processes.add(p);
        waitUntil(()->{assertTrue(p.isAlive());return Files.exists(ready);},60);
        return new Node(p,JSON.readTree(Files.readString(ready)).path("port").asInt());
    }
    void startRouter(Node a,Node b) throws Exception {
        Path config=directory.resolve("router-config.json"),ready=directory.resolve("router-ready.json");
        Files.writeString(config,JSON.writeValueAsString(Map.of("scope",fixture.scope,"nodes",List.of(Map.of("port",a.port),Map.of("port",b.port)),
                "routing","affinity","ready",ready.toString())));
        Process p=new ProcessBuilder(System.getProperty("benchmark.node","node"),"../yjs-codec/scripts/experiment-router.mjs",config.toString())
                .redirectErrorStream(true).redirectOutput(directory.resolve("router.log").toFile()).start();processes.add(p);
        waitUntil(()->{assertTrue(p.isAlive());return Files.exists(ready);},10);
        routerPort=JSON.readTree(Files.readString(ready)).path("port").asInt();
    }
    Peer connect(String id) throws Exception {return fixture.connect(routerPort,10,id,"10."+id);}
    JsonNode routerState() {
        try {
            var response=fixture.http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+routerPort))
                    .version(HttpClient.Version.HTTP_1_1).timeout(Duration.ofSeconds(2)).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,response.statusCode());return JSON.readTree(response.body());
        }
        catch(Exception e) {throw new IllegalStateException(e);}
    }
    String materialize(byte[] state) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:18090/materialize")).timeout(Duration.ofSeconds(5))
                .header("Content-Type","application/json").header("X-Codec-Token","local-codec-development-token")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("snapshot",Base64.getEncoder().encodeToString(state),"updates",List.of())))).build();
        var response=fixture.http.send(request,HttpResponse.BodyHandlers.ofString());assertEquals(200,response.statusCode());
        return JSON.readTree(response.body()).path("text").asText();
    }
    static void waitUntil(BooleanSupplier condition,int seconds) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        while(!condition.getAsBoolean() && System.nanoTime()<deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(),"Timed out waiting for failure/recovery condition");
    }
    static String quote(String v) {return "\""+v.replace("\\","\\\\").replace("\"","\\\"")+"\"";}
}
