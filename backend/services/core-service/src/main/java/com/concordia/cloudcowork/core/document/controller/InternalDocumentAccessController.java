package com.concordia.cloudcowork.core.document.controller;

import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.core.document.service.DocumentAccessService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import com.concordia.cloudcowork.core.chat.ChatDeliveryService;
import com.concordia.cloudcowork.core.chat.RecoveryNotificationDto;
import jakarta.validation.Valid;
import java.util.Map;

/** 仅供 collaboration 调用；不能用客户端自报 userId 代替服务身份认证。 */
@RestController
@RequestMapping("/internal/v1/documents")
public class InternalDocumentAccessController {
    private final DocumentAccessService service;
    private final com.concordia.cloudcowork.core.identity.service.LoginSessionService loginSessions;
    private final byte[] serviceToken;
    private final ChatDeliveryService chat;

    public InternalDocumentAccessController(DocumentAccessService service, ChatDeliveryService chat, com.concordia.cloudcowork.core.identity.service.LoginSessionService loginSessions,
            @Value("${app.realtime.internal-service-token:}") String token) {
        this.service = service; this.loginSessions = loginSessions;
        this.chat = chat;
        this.serviceToken = token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/{documentId}/recovery-notification")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> recoveryNotification(
            @PathVariable Long documentId, @Valid @RequestBody RecoveryNotificationDto notification,
            @RequestHeader(value = "X-Internal-Service-Token", required = false) String token) {
        if (serviceToken.length == 0 || token == null || !MessageDigest.isEqual(serviceToken,
                token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(403).body(ApiResponse.fail("INTERNAL_ACCESS_DENIED", "Service authentication is required"));
        }
        if (documentId <= 0) return ResponseEntity.badRequest().body(ApiResponse.fail("VALIDATION_ERROR", "Invalid document"));
        chat.recoveryCompleted(documentId, notification);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(ApiResponse.ok(Map.of("accepted", true)));
    }

    @GetMapping("/{documentId}/access")
    public ResponseEntity<ApiResponse<DocumentAccessDto>> access(
            @PathVariable Long documentId, @RequestParam Long userId, @RequestParam Long workspaceId, @RequestParam String sessionId,
            @RequestHeader(value = "X-Internal-Service-Token", required = false) String token) {
        if (serviceToken.length == 0 || token == null || !MessageDigest.isEqual(serviceToken,
                token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(403)
                    .body(ApiResponse.fail("INTERNAL_ACCESS_DENIED", "Service authentication is required"));
        }
        if (!loginSessions.isActive(sessionId, userId)) return ResponseEntity.status(404)
                .body(ApiResponse.fail("DOCUMENT_NOT_ACCESSIBLE", "Login session is no longer active"));
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(ApiResponse.ok(service.findReadableAccess(userId, workspaceId, documentId)));
    }
}
