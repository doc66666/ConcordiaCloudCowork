package com.concordia.cloudcowork.collaborationservice.service;
import com.concordia.cloudcowork.collaborationservice.model.dto.*;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import java.util.List;
public interface DocumentContentService {
    DocumentSnapshot initialize(long documentId);
    DocumentUpdateAppendResultDto append(ClientUpdateDto update);
    List<ServerUpdateDto> readAfter(long documentId,long after,int count);
    DocumentWatermarksDto watermarks(long documentId);
    long head(long documentId);
    String generation(long documentId);
    long archived(long documentId);
}
