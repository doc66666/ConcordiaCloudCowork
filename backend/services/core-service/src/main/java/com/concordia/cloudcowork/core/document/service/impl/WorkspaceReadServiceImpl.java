package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.client.DocumentTextClient;
import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.*;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
public class WorkspaceReadServiceImpl implements WorkspaceReadService {
    private final DocumentMapper nodes;
    private final WorkspaceMapper workspaces;
    private final DocumentAccessService access;
    private final DocumentTextClient text;
    private final String token;
    public WorkspaceReadServiceImpl(DocumentMapper nodes, WorkspaceMapper workspaces, DocumentAccessService access,
            DocumentTextClient text, @Value("${app.realtime.internal-service-token:}") String token) {
        this.nodes=nodes; this.workspaces=workspaces; this.access=access; this.text=text; this.token=token;
    }
    private void authorize(long userId,long workspaceId) {
        // Always revalidate before the client may reuse cached text; no stale permission cache here.
        if(userId<=0 || workspaceId<=0) throw new WorkspaceNotFoundException();
        workspaces.findVisibleById(workspaceId,userId).orElseThrow(WorkspaceNotFoundException::new);
    }
    @Override public List<DocumentNode> nodes(long userId,long workspaceId,List<Long> ids) {
        if(ids==null || ids.isEmpty() || ids.size()>8 || ids.stream().anyMatch(id->id==null || id<=0))
            throw new InvalidDocumentRequestException("Expected 1..8 positive node IDs");
        authorize(userId,workspaceId);
        return nodes.findReadNodes(workspaceId,ids.stream().distinct().toList());
    }
    @Override public Map<String,Object> tree(long userId,long workspaceId,Long parentId,long afterId,int limit,String query) {
        if(afterId<0 || limit<1 || limit>100 || (parentId!=null && parentId<=0) || query==null || query.length()>255)
            throw new InvalidDocumentRequestException();
        authorize(userId,workspaceId);
        String path="w"+workspaceId;
        if(parentId!=null) {
            var parent=nodes.findById(workspaceId,parentId).orElseThrow(DocumentNotFoundException::new);
            if(parent.getType()!=DocumentNodeType.FOLDER) throw new DocumentParentNotFolderException();
            path=parent.getPath();
        }
        var page=nodes.findReadTree(workspaceId,path,parentId==null?0:parentId,query.strip(),afterId,limit+1);
        var items=page.stream().limit(limit).toList();
        return Map.of("items",items,"more",page.size()>limit,"nextAfterId",items.isEmpty()?afterId:items.getLast().getId());
    }
    @Override public Map<String,Object> text(long userId,long workspaceId,long documentId,int offset,int limit) {
        if(offset<0 || offset>2_000_000 || limit<1 || limit>16000) throw new InvalidDocumentRequestException();
        access.findReadableAccess(userId,workspaceId,documentId);
        if(token.isBlank()) throw new IllegalStateException("Internal document read credential is not configured");
        var result=text.read(documentId,offset,limit,token);
        // Slow cold materialization must not return after the caller was removed from the space.
        access.findReadableAccess(userId,workspaceId,documentId);
        return result;
    }
}
