package com.concordia.cloudcowork.collaborationservice.controller;

import com.concordia.cloudcowork.collaborationservice.service.DocumentEditService;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@RequestMapping("/internal/v1/documents/{documentId}/edit")
@ConditionalOnProperty(prefix="app.document-log",name="enabled",havingValue="true")
public class DocumentEditController {
    private final DocumentEditService edits;
    private final byte[] credential;
    public DocumentEditController(DocumentEditService edits,@Value("${app.realtime.internal-service-token:}") String token) {
        this.edits=edits; credential=token.getBytes(StandardCharsets.UTF_8);
    }
    @PostMapping
    public Map<String,Object> execute(@PathVariable long documentId,@RequestBody Map<String,String> body,
            @RequestHeader(value="X-Internal-Service-Token",required=false) String credentialToken) {
        if(credential.length==0 || credentialToken==null || !MessageDigest.isEqual(credential,credentialToken.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        try {
            long user=Long.parseLong(body.get("userId"));
            String action=body.getOrDefault("action","");
            UUID token=UUID.fromString(body.get("token"));
            return switch(action) {
                case "acquire", "renew", "release" -> edits.lease(documentId,user,action,token,body.getOrDefault("mode",""));
                case "snapshot" -> edits.snapshot(documentId,user,token);
                case "save" -> edits.save(documentId,user,token,body.get("generation"),body.get("serverSeq"),
                        UUID.fromString(body.get("clientId")),body.get("payload"));
                default -> throw new IllegalArgumentException("Invalid action");
            };
        } catch(IllegalArgumentException | NullPointerException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
    }
    @ExceptionHandler(RealtimeRequestException.class)
    ResponseEntity<Map<String,String>> rejected(RealtimeRequestException e) {
        String code=e.getCode().name();
        int status=Set.of("FILE_EDIT_BUSY","FILE_EDIT_LEASE_LOST","DOCUMENT_VERSION_CONFLICT","RESYNC_REQUIRED").contains(code)?409:503;
        return ResponseEntity.status(status).body(Map.of("code",code));
    }
}
