package com.concordia.cloudcowork.collaborationservice.service;

import java.util.Map;

public interface DocumentTextService {
    Map<String,Object> read(long documentId, int offset, int limit);
}
