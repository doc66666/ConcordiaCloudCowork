package com.concordia.cloudcowork.core.document.controller;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.service.WorkspaceReadService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/read")
public class WorkspaceReadController {
    private final WorkspaceReadService reads;
    public WorkspaceReadController(WorkspaceReadService reads) { this.reads=reads; }
    @GetMapping("/tree")
    public ResponseEntity<ApiResponse<Map<String,Object>>> tree(@PathVariable long workspaceId,
            @RequestParam(required=false) Long parentId,@RequestParam(defaultValue="0") long afterId,
            @RequestParam(defaultValue="100") int limit,@RequestParam(defaultValue="") String query,
            @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().header("Cache-Control","no-store").body(ApiResponse.ok(
                reads.tree(Long.parseLong(jwt.getSubject()),workspaceId,parentId,afterId,limit,query)));
    }
    @PostMapping("/nodes")
    public ResponseEntity<ApiResponse<List<DocumentNode>>> nodes(@PathVariable long workspaceId,
            @RequestBody List<Long> ids,@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().header("Cache-Control","no-store").body(ApiResponse.ok(
                reads.nodes(Long.parseLong(jwt.getSubject()),workspaceId,ids)));
    }
    @GetMapping("/documents/{documentId}")
    public ResponseEntity<ApiResponse<Map<String,Object>>> text(@PathVariable long workspaceId,@PathVariable long documentId,
            @RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="8000") int limit,
            @AuthenticationPrincipal Jwt jwt) {
        try {
            return ResponseEntity.ok().header("Cache-Control","no-store").body(ApiResponse.ok(
                    reads.text(Long.parseLong(jwt.getSubject()),workspaceId,documentId,offset,limit)));
        } catch(feign.FeignException e) {
            if(e.status()==413) return ResponseEntity.status(413).body(ApiResponse.fail(
                    "FILE_TOO_LARGE","Document exceeds the bounded text read budget"));
            return ResponseEntity.status(503).header("Retry-After","2").body(ApiResponse.fail(
                    "DOCUMENT_READ_UNAVAILABLE","Document text is temporarily unavailable; retry without editing"));
        }
    }
}
