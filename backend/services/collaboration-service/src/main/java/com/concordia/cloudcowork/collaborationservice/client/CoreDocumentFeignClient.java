package com.concordia.cloudcowork.collaborationservice.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "core-service")
public interface CoreDocumentFeignClient {

    @GetMapping("/internal/v1/documents/{documentId}/access")
    ResponseEntity<String> checkAccess(
            @PathVariable("documentId") Long documentId,
            @RequestParam("userId") Long userId,
            @RequestParam("workspaceId") Long workspaceId,
            @RequestHeader("X-Internal-Service-Token") String serviceToken
    );
}
