package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.service.*;
import com.concordia.cloudcowork.core.document.client.DocumentTextClient;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
public class DocumentEditServiceImpl implements DocumentEditService {
    private final DocumentAccessService access;
    private final DocumentTextClient client;
    private final String credential;
    public DocumentEditServiceImpl(DocumentAccessService access,DocumentTextClient client,
            @Value("${app.realtime.internal-service-token:}") String credential) {
        this.access=access;this.client=client;this.credential=credential;
    }
    @Override public Map<String,Object> execute(long user,long workspace,long document,String action,Map<String,String> input) {
        var permitted=access.findReadableAccess(user,workspace,document);
        if(!Set.of("OWNER","ADMIN","EDITOR").contains(permitted.getRole())) throw new WorkspaceForbiddenException();
        var body=new HashMap<String,String>();
        // Never forward client-provided identity or action to an internal endpoint.
        for(String field:List.of("token","mode","generation","serverSeq","clientId","payload"))
            if(input.get(field)!=null) body.put(field,input.get(field));
        body.put("userId",Long.toString(user)); body.put("action",action);
        if(action.equals("acquire")) {
            if(!Set.of("HUMAN","AGENT").contains(body.getOrDefault("mode",""))) throw new InvalidDocumentRequestException();
            body.put("token",UUID.randomUUID().toString());
        }
        if(credential.isBlank()) throw new IllegalStateException("Internal credential unavailable");
        var result=client.edit(document,body,credential);
        if(action.equals("snapshot")) access.findReadableAccess(user,workspace,document);
        return result;
    }
}
