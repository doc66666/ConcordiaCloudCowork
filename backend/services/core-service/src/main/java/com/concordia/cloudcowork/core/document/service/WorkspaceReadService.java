package com.concordia.cloudcowork.core.document.service;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import java.util.List;
import java.util.Map;

public interface WorkspaceReadService {
    List<DocumentNode> nodes(long userId, long workspaceId, List<Long> ids);
    Map<String,Object> tree(long userId, long workspaceId, Long parentId, long afterId, int limit, String query);
    Map<String,Object> text(long userId, long workspaceId, long documentId, int offset, int limit);
}
