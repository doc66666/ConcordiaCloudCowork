package com.concordia.cloudcowork.collaborationservice.service.impl;
import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.service.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentContentServiceImpl implements DocumentContentService {
    private final DocumentUpdateLogService logs;
    private final DocumentArchiveService archive;
    private final YjsCodecClient codec;
    public DocumentContentServiceImpl(DocumentUpdateLogService logs,DocumentArchiveService archive,YjsCodecClient codec) {
        this.logs=logs; this.archive=archive; this.codec=codec;
    }
    public DocumentSnapshot initialize(long id) { return archive.initialize(id); }
    public DocumentUpdateAppendResultDto append(ClientUpdateDto update) {
        codec.validate(update.getPayload());
        return logs.append(update);
    }
    public List<ServerUpdateDto> readAfter(long id,long after,int count) {
        String generation=logs.generation(id);
        List<ServerUpdateDto> batch;
        try { batch=logs.readAfter(id,after,count); }
        catch(RealtimeRequestException e) {
            if(e.getCode()!=RealtimeErrorCode.RESYNC_REQUIRED) throw e;
            batch=archive.readAfter(id,after,count);
            long cursor=after;
            for(var u:batch) { if(u.getServerSeq()!=++cursor) throw e; }
            if(batch.isEmpty()) throw e;
        }
        if(!generation.equals(logs.generation(id))) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed");
        for(var update:batch) update.setGeneration(generation);
        return batch;
    }
    public String generation(long id) { return logs.generation(id); }
    public long head(long id) {
        Long head=logs.head(id);
        if(head==null) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Document log needs recovery");
        return head;
    }
    public long archived(long id) { return logs.archived(id); }
}
