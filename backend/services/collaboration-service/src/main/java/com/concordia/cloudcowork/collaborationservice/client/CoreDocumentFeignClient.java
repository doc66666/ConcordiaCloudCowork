package com.concordia.cloudcowork.collaborationservice.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import java.util.Map;

@FeignClient(name = "core-service")
public interface CoreDocumentFeignClient {

    @PostMapping("/internal/v1/documents/{documentId}/recovery-notification")
    ResponseEntity<String> recoveryNotification(
            @PathVariable("documentId") Long documentId,
            @RequestBody Map<String, String> notification,
            @RequestHeader("X-Internal-Service-Token") String serviceToken);

    @GetMapping("/internal/v1/documents/{documentId}/access")
    ResponseEntity<String> checkAccess(
            @PathVariable("documentId") Long documentId,
            @RequestParam("userId") Long userId,
            @RequestParam("workspaceId") Long workspaceId,
            @RequestParam("sessionId") String sessionId,
            @RequestHeader("X-Internal-Service-Token") String serviceToken
    );
}
