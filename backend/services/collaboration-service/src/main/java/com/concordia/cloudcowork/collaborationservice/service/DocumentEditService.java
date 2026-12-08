package com.concordia.cloudcowork.collaborationservice.service;

import java.util.Map;
import java.util.UUID;

public interface DocumentEditService {
    Map<String,Object> lease(long documentId, long userId, String action, UUID token, String mode);
    Map<String,Object> snapshot(long documentId, long userId, UUID token);
    Map<String,Object> save(long documentId, long userId, UUID token, String generation,
                            String expectedHead, UUID clientId, String payload);
}
