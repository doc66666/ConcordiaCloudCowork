package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/** Chat 不复制账户与空间权限。用户身份仍由现有 Spring Security / JWT 黑名单校验。 */
@RestController
public class InternalChatController {
    private final ReferenceDataService references;
    private final WorkspaceMapper workspaces;
    private final String token;

    public InternalChatController(ReferenceDataService references, WorkspaceMapper workspaces,
            @Value("${app.chat.internal-service-token:}") String token) {
        this.references = references;
        this.workspaces = workspaces;
        this.token = token;
    }

    @GetMapping("/internal/v1/chat/context")
    public ResponseEntity<ApiResponse<Map<String, String>>> context(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "X-Internal-Chat-Token", defaultValue = "") String supplied,
            @RequestParam(required = false) Long workspaceId,
            @RequestParam(required = false) String email) {
        if (token.isBlank() || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8))) return denied();
        long userId = Long.parseLong(jwt.getSubject());
        if (references.findUser(userId).filter(u -> u.getStatus() == UserStatus.ACTIVE).isEmpty())
            return denied();
        Map<String, String> data = new LinkedHashMap<>();
        data.put("userId", Long.toString(userId));
        if (workspaceId != null) {
            // 聊天初版每次群读写复核当前成员，避免 Chat 另存权限副本或依赖长连接失效。
            var workspace = workspaces.findVisibleById(workspaceId, userId);
            if (workspace.isEmpty()) return denied();
            data.put("workspaceId", workspaceId.toString());
            data.put("workspaceName", workspace.get().getName());
        }
        if (email != null) {
            if (email.length() > 254 || email.isBlank()) return denied();
            var peer = references.findUserByEmail(email).filter(u -> u.getStatus() == UserStatus.ACTIVE);
            if (peer.isEmpty() || peer.get().getId().longValue() == userId) return denied();
            data.put("peerId", peer.get().getId().toString());
        }
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    private ResponseEntity<ApiResponse<Map<String, String>>> denied() {
        return ResponseEntity.status(403).body(ApiResponse.fail("FORBIDDEN", "Chat access denied"));
    }
}
