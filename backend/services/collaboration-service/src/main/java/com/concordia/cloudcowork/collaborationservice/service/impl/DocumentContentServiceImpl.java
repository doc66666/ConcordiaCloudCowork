package com.concordia.cloudcowork.collaborationservice.service.impl;
import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Operation.APPEND;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Outcome.*;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Stage.*;
import com.concordia.cloudcowork.collaborationservice.model.enums.DocumentUpdateAppendStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentContentServiceImpl implements DocumentContentService {
    private final DocumentUpdateLogService logs;
    private final DocumentArchiveService archive;
    private final YjsCodecClient codec;
    private DocumentRecoveryService recovery;
    private DocumentUpdateNotifier notifier;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setNotifier(DocumentUpdateNotifier notifier) { this.notifier=notifier; }
    private DocumentMetrics metrics = DocumentMetrics.NOOP;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(DocumentMetrics metrics) { this.metrics = metrics; }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setRecovery(DocumentRecoveryService recovery) { this.recovery=recovery; }
    public DocumentContentServiceImpl(DocumentUpdateLogService logs,DocumentArchiveService archive,YjsCodecClient codec) {
        this.logs=logs; this.archive=archive; this.codec=codec;
    }
    public DocumentSnapshot initialize(long id) { return archive.initialize(id); }
    public DocumentUpdateAppendResultDto append(ClientUpdateDto update) {
        long started = System.nanoTime();
        try {
            metrics.measure(CODEC_VALIDATE, () -> { codec.validate(update.getPayload()); return null; });
            var result = metrics.measure(REDIS_APPEND, () -> logs.append(update));
            boolean duplicate = result.getStatus() == DocumentUpdateAppendStatus.DUPLICATE;
            metrics.finish(APPEND, duplicate ? DUPLICATE : SUCCESS, started);
            if (!duplicate) metrics.appendedBytes(update.getPayload().length);
            if (notifier != null) notifier.appended(update.getDocumentId());
            return result;
        } catch (RuntimeException error) {
            metrics.finish(APPEND, FAILURE, started);
            throw error;
        }
    }
    public List<ServerUpdateDto> readAfter(long id,long after,int count) {
        String generation=logs.generation(id);
        List<ServerUpdateDto> batch;
        try { batch=logs.readAfter(id,after,count); }
        catch(RealtimeRequestException e) {
            if(e.getCode()!=RealtimeErrorCode.RESYNC_REQUIRED) throw e;
            metrics.archiveFallback();
            batch=archive.readAfter(id,after,count);
            long cursor=after;
            for(var u:batch) { if(u.getServerSeq()!=++cursor) {
                if(recovery!=null) recovery.request(id,"Delivery log gap");throw e;
            } }
            if(batch.isEmpty()) { if(recovery!=null) recovery.request(id,"Delivery log gap");throw e; }
        }
        if(!generation.equals(logs.generation(id))) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Log generation changed");
        for(var update:batch) update.setGeneration(generation);
        return batch;
    }
    public String generation(long id) { return logs.generation(id); }
    public DocumentWatermarksDto watermarks(long id) { return logs.watermarks(id); }
    public long head(long id) {
        Long head=logs.head(id);
        if(head==null) throw new RealtimeRequestException(RealtimeErrorCode.RESYNC_REQUIRED,"Document log needs recovery");
        return head;
    }
    public long archived(long id) { return logs.archived(id); }
}
