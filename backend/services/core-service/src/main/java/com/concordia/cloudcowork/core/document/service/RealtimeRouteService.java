package com.concordia.cloudcowork.core.document.service;

import java.util.List;

public interface RealtimeRouteService {
    String selectEndpoint(long documentId,List<String> failedEndpoints);
}
