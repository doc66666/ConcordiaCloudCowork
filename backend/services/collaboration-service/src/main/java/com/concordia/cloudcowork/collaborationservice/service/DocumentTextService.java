package com.concordia.cloudcowork.collaborationservice.service;

import java.util.Map;

public interface DocumentTextService {
    com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot snapshot(long documentId);
    Map<String,Object> read(long documentId, int offset, int limit);
}
