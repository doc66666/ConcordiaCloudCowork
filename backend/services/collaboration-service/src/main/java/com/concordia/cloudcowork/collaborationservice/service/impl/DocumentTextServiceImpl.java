package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.mapper.DocumentArchiveMapper;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** A bounded, disposable text projection, never an authorization cache or editing lease. */
@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentTextServiceImpl implements DocumentTextService {
    private final DocumentArchiveMapper archive;
    private final DocumentUpdateLogService logs;
    private final DocumentContentService content;
    private final YjsCodecClient codec;
    private final Semaphore readers=new Semaphore(2);
    private final LinkedHashMap<Long,Entry> cache=new LinkedHashMap<>(16,.75f,true);
    private int cachedCharacters;
    private static class Entry {
        final String generation,text; final long seq,expires;
        Entry(String generation,long seq,String text) {
            this.generation=generation; this.seq=seq; this.text=text;
            this.expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
        }
    }
    public DocumentTextServiceImpl(DocumentArchiveMapper archive,DocumentUpdateLogService logs,
            DocumentContentService content,YjsCodecClient codec) {
        this.archive=archive;this.logs=logs;this.content=content;this.codec=codec;
    }
    @Override public Map<String,Object> read(long id,int offset,int limit) {
        if(id<=0 || offset<0 || offset>2_000_000 || limit<1 || limit>16000)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        DocumentWatermarksDto before=null;
        try { before=logs.watermarks(id); }
        catch(RealtimeRequestException e) { if(e.getCode()!=RealtimeErrorCode.RESYNC_REQUIRED) throw e; }
        if(before!=null) {
            synchronized(cache) {
                var hit=cache.get(id);
                if(hit!=null && hit.expires>System.nanoTime() && hit.seq==before.getHead()
                        && hit.generation.equals(before.getGeneration())) return page(hit,offset,limit,true);
            }
        }
        if(!readers.tryAcquire()) throw unavailable();
        try {
            var snapshot=collectSnapshot(id);
            byte[] payload=snapshot.getPayload();
            String text=codec.materialize(payload);
            if(!snapshot.getGeneration().equals(logs.generation(id))) throw unavailable();
            if(text.length()>2_000_000) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            var result=new Entry(snapshot.getGeneration(),snapshot.getServerSeq(),text);
            synchronized(cache) {
                var old=cache.remove(id); if(old!=null) cachedCharacters-=old.text.length();
                cache.put(id,result);cachedCharacters+=text.length();
                while(cache.size()>16 || cachedCharacters>4_000_000) {
                    var first=cache.entrySet().iterator(); var removed=first.next();
                    cachedCharacters-=removed.getValue().text.length();first.remove();
                }
            }
            return page(result,offset,limit,false);
        } finally { readers.release(); }
    }
    @Override public com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot snapshot(long id) {
        if(id<=0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        if(!readers.tryAcquire()) throw unavailable();
        try { return collectSnapshot(id); } finally { readers.release(); }
    }
    private com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot collectSnapshot(long id) {
        String before=null;
        try { before=logs.generation(id); }
        catch(RealtimeRequestException e) { if(e.getCode()!=RealtimeErrorCode.RESYNC_REQUIRED) throw e; }
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        var base=archive.snapshot(id,false,false);
        if(base==null) {
            // Brand-new DOCUMENT has no archive row yet. Reuse the existing bounded empty initialization.
            base=content.initialize(id);
            before=base.getGeneration();
        }
        if(base.isDeleted()) throw unavailable();
        var target=logs.watermarks(id);
        if(before==null || !before.equals(target.getGeneration())) throw unavailable();
        if(base.getServerSeq()>target.getHead()) throw unavailable();
        byte[] payload=base.getPayload();
        long cursor=base.getServerSeq(); int bytes=payload.length,batches=0;
        if(bytes>8*1024*1024) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        while(cursor<target.getHead()) {
            if(++batches>128 || System.nanoTime()>deadline) throw unavailable();
            List<ServerUpdateDto> updates;
            if(cursor<base.getDurableSeq()) {
                updates=archive.snapshotUpdates(id,cursor,Math.min(base.getDurableSeq(),target.getHead()),64,1024*1024);
            } else {
                try { updates=logs.readForArchive(id,cursor,64,1024*1024); }
                catch(RealtimeRequestException e) {
                if(e.getCode()!=RealtimeErrorCode.RESYNC_REQUIRED) throw e;
                updates=archive.snapshotUpdates(id,cursor,target.getHead(),64,1024*1024);
                }
            }
            var delta=new ArrayList<byte[]>();
            for(var update:updates) {
                if(update.getServerSeq()>target.getHead()) break;
                if(update.getServerSeq()!=cursor+1) throw unavailable();
                cursor=update.getServerSeq(); bytes+=update.getPayload().length;
                if(bytes>8*1024*1024) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
                delta.add(update.getPayload());
            }
            if(delta.isEmpty()) throw unavailable(); // Never return a silently incomplete document.
            payload=codec.merge(payload,delta);
        }
        if(System.nanoTime()>deadline) throw unavailable();
        if(!target.getGeneration().equals(logs.generation(id))) throw unavailable();
        var result=new com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot(target.getHead(),payload);
        result.setGeneration(target.getGeneration()); return result;
    }
    private Map<String,Object> page(Entry entry,int offset,int limit,boolean cached) {
        int start=Math.min(offset,entry.text.length());
        if(start>0 && start<entry.text.length() && Character.isLowSurrogate(entry.text.charAt(start))) start--;
        int end=Math.min(entry.text.length(),start+limit);
        if(end<entry.text.length() && end>start && Character.isHighSurrogate(entry.text.charAt(end-1))) end--;
        if(end==start && end<entry.text.length()) end=Math.min(end+2,entry.text.length());
        var result=new LinkedHashMap<String,Object>();
        result.put("text",entry.text.substring(start,end));result.put("offset",start);
        result.put("nextOffset",end<entry.text.length()?end:null);result.put("totalCharacters",entry.text.length());
        result.put("revision","yjs:"+entry.generation+":"+entry.seq);result.put("serverSeq",Long.toString(entry.seq));
        result.put("generation",entry.generation);result.put("cached",cached);
        result.put("consistency","server-accepted-watermark");
        return result;
    }
    private ResponseStatusException unavailable() { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE); }
}
