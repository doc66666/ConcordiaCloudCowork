package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

@Service
@ConditionalOnProperty(prefix="app.document-log", name="enabled", havingValue="true")
public class DocumentEditServiceImpl implements DocumentEditService {
    private final RedisTemplate<String,byte[]> redis;
    private final DocumentUpdateLogKeys keys;
    private final DocumentTextService text;
    private final DocumentContentService content;
    private final DocumentArchiveService archive;
    private final DefaultRedisScript<List> script = new DefaultRedisScript<>();
    public DocumentEditServiceImpl(@Qualifier("documentLogRedisTemplate") RedisTemplate<String,byte[]> redis,
            DocumentUpdateLogKeys keys, DocumentTextService text, DocumentContentService content, DocumentArchiveService archive) {
        this.redis=redis; this.keys=keys; this.text=text; this.content=content; this.archive=archive;
        script.setLocation(new ClassPathResource("redis/document-edit-lease.lua")); script.setResultType(List.class);
    }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    @Override public Map<String,Object> lease(long id,long userId,String action,UUID token,String mode) {
        if(id<=0 || userId<=0 || token==null) throw new IllegalArgumentException("Invalid edit identity");
        var result=redis.execute(script,List.of(keys.agentEditLease(id),keys.humanEditLeases(id),keys.generation(id)),
                bytes(action),bytes(userId+":"+token),bytes(mode));
        if(result==null || result.isEmpty()) throw new IllegalStateException("Edit lease unavailable");
        String status=new String((byte[])result.getFirst(),StandardCharsets.UTF_8);
        if(result.size()!=2) throw new RealtimeRequestException(RealtimeErrorCode.valueOf(status),status);
        return Map.of("token",token.toString(),"mode",status,"expiresAt",Instant.ofEpochMilli(
                Long.parseLong(new String((byte[])result.get(1),StandardCharsets.UTF_8))).toString());
    }
    @Override public Map<String,Object> snapshot(long id,long userId,UUID token) {
        lease(id,userId,"check",token,"");
        var snapshot=text.snapshot(id);
        lease(id,userId,"check",token,"");
        return Map.of("payload",Base64.getEncoder().encodeToString(snapshot.getPayload()),
                "generation",snapshot.getGeneration(),"serverSeq",Long.toString(snapshot.getServerSeq()));
    }
    @Override public Map<String,Object> save(long id,long userId,UUID token,String generation,
            String expectedHead,UUID clientId,String payload) {
        lease(id,userId,"check",token,"");
        if(generation==null || !generation.matches("[0-9a-fA-F-]{36}") || expectedHead==null
                || !expectedHead.matches("0|[1-9][0-9]{0,18}") || payload==null || payload.length()>1_400_000)
            throw new IllegalArgumentException("Invalid document update");
        Long.parseLong(expectedHead);
        var update=new ClientUpdateDto(); update.setDocumentId(id); update.setGeneration(generation);
        update.setClientInstanceId(clientId.toString()); update.setClientSeq(1);
        update.setPayload(Base64.getDecoder().decode(payload));
        // These two fields are assigned ONLY by this trusted HTTP path, never by WebSocket decoding.
        update.setAgentEditIdentity(userId+":"+token); update.setExpectedHead(expectedHead);
        var result=content.append(update);
        // One explicit Agent save waits for durability; ordinary keystrokes retain asynchronous archiving.
        boolean durable=false;
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        for(int attempt=0;attempt<20 && System.nanoTime()<deadline;attempt++) {
            archive.archiveOnce(id);
            durable=content.archived(id)>=result.getServerSeq();
            if(durable) break;
            try { Thread.sleep(100); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        return Map.of("accepted",true,"durable",durable,"serverSeq",Long.toString(result.getServerSeq()));
    }
}
