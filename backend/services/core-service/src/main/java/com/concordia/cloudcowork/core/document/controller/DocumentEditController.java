package com.concordia.cloudcowork.core.document.controller;

import com.concordia.cloudcowork.core.document.service.DocumentEditService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/documents/{documentId}")
public class DocumentEditController {
    private final DocumentEditService edits;
    private final ObjectMapper json;
    public DocumentEditController(DocumentEditService edits,ObjectMapper json) { this.edits=edits;this.json=json; }
    private ApiResponse<Map<String,Object>> execute(Jwt jwt,long w,long d,String action,Map<String,String> body) {
        return ApiResponse.ok(edits.execute(Long.parseLong(jwt.getSubject()),w,d,action,body));
    }
    @PostMapping("/edit-lease")
    public ApiResponse<Map<String,Object>> acquire(@PathVariable long workspaceId,@PathVariable long documentId,
            @RequestBody Map<String,String> body,@AuthenticationPrincipal Jwt jwt) { return execute(jwt,workspaceId,documentId,"acquire",body); }
    @PutMapping("/edit-lease")
    public ApiResponse<Map<String,Object>> renew(@PathVariable long workspaceId,@PathVariable long documentId,
            @RequestBody Map<String,String> body,@AuthenticationPrincipal Jwt jwt) { return execute(jwt,workspaceId,documentId,"renew",body); }
    @DeleteMapping("/edit-lease")
    public ApiResponse<Map<String,Object>> release(@PathVariable long workspaceId,@PathVariable long documentId,
            @RequestParam String token,@AuthenticationPrincipal Jwt jwt) { return execute(jwt,workspaceId,documentId,"release",Map.of("token",token)); }
    @GetMapping("/edit-content")
    public ResponseEntity<ApiResponse<Map<String,Object>>> snapshot(@PathVariable long workspaceId,@PathVariable long documentId,
            @RequestParam String token,@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().header("Cache-Control","no-store").body(execute(jwt,workspaceId,documentId,"snapshot",Map.of("token",token)));
    }
    @PutMapping("/edit-content")
    public ApiResponse<Map<String,Object>> save(@PathVariable long workspaceId,@PathVariable long documentId,
            @RequestBody Map<String,String> body,@AuthenticationPrincipal Jwt jwt) { return execute(jwt,workspaceId,documentId,"save",body); }
    @ExceptionHandler(feign.FeignException.class)
    public ResponseEntity<ApiResponse<Object>> failed(feign.FeignException e) {
        String code="DOCUMENT_EDIT_UNAVAILABLE";
        try {
            String supplied=json.readTree(e.contentUTF8()).path("code").asText();
            if(Set.of("FILE_EDIT_BUSY","FILE_EDIT_LEASE_LOST","DOCUMENT_VERSION_CONFLICT","RESYNC_REQUIRED").contains(supplied)) code=supplied;
        } catch(Exception ignored) { }
        int status=e.status()==409?409:e.status()==400?400:e.status()==413?413:503;
        return ResponseEntity.status(status).body(ApiResponse.fail(code,code));
    }
}
