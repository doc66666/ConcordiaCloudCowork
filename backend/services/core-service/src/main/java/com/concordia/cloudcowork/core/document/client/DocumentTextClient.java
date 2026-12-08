package com.concordia.cloudcowork.core.document.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

/** Internal read-only projection. Core remains the user authorization boundary. */
@FeignClient(name="collaboration-service", contextId="documentTextClient")
public interface DocumentTextClient {
    @PostMapping("/internal/v1/documents/{documentId}/edit")
    Map<String,Object> edit(@PathVariable long documentId,@RequestBody Map<String,String> body,
            @RequestHeader("X-Internal-Service-Token") String token);
    @GetMapping("/internal/v1/documents/{documentId}/text")
    Map<String,Object> read(@PathVariable long documentId, @RequestParam int offset, @RequestParam int limit,
            @RequestHeader("X-Internal-Service-Token") String token);
}
