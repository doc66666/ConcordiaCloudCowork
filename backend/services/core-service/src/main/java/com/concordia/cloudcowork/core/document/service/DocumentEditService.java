package com.concordia.cloudcowork.core.document.service;
import java.util.Map;
public interface DocumentEditService {
    Map<String,Object> execute(long userId,long workspaceId,long documentId,String action,Map<String,String> input);
}
