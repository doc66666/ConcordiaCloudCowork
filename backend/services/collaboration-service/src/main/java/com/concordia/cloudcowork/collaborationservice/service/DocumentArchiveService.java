package com.concordia.cloudcowork.collaborationservice.service;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import java.util.List;
public interface DocumentArchiveService {
    DocumentSnapshot initialize(long documentId);
    List<ServerUpdateDto> readAfter(long documentId, long after, int count);
    void archiveOnce(long documentId);
}
