package com.concordia.cloudcowork.collaborationservice.controller;

import com.concordia.cloudcowork.collaborationservice.service.DocumentTextService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentTextController {
    private final DocumentTextService text;
    private final byte[] credential;
    public DocumentTextController(DocumentTextService text,@Value("${app.realtime.internal-service-token:}") String token) {
        this.text=text;this.credential=token.getBytes(StandardCharsets.UTF_8);
    }
    @GetMapping("/internal/v1/documents/{documentId}/text")
    public ResponseEntity<Map<String,Object>> read(@PathVariable long documentId,
            @RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="8000") int limit,
            @RequestHeader(value="X-Internal-Service-Token",required=false) String token) {
        if(credential.length==0 || token==null || !MessageDigest.isEqual(credential,token.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        try { return ResponseEntity.ok().header("Cache-Control","no-store").body(text.read(documentId,offset,limit)); }
        catch(com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
