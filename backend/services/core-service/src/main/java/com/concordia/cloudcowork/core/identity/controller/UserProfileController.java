package com.concordia.cloudcowork.core.identity.controller;

import com.concordia.cloudcowork.core.identity.mapper.UserProfileMapper;
import com.concordia.cloudcowork.core.identity.model.dto.UserProfileDto;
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
import java.util.List;

/** Bounded display lookup. Public access is workspace-scoped; Chat must first authorize the conversation. */
@RestController
public class UserProfileController {
    private final UserProfileMapper profiles;
    private final WorkspaceMapper spaces;
    private final ReferenceDataService references;
    private final String token;
    public UserProfileController(UserProfileMapper profiles,WorkspaceMapper spaces,ReferenceDataService references,
            @Value("${app.chat.internal-service-token:}") String token) {
        this.profiles=profiles; this.spaces=spaces; this.references=references; this.token=token;
    }
    @GetMapping("/api/v1/workspaces/{workspaceId}/people")
    public ResponseEntity<ApiResponse<List<UserProfileDto>>> people(@AuthenticationPrincipal Jwt jwt,
            @PathVariable long workspaceId,@RequestParam List<Long> ids) {
        long actor=Long.parseLong(jwt.getSubject());
        if (!active(actor) || spaces.findVisibleById(workspaceId,actor).isEmpty()) return denied();
        return read(ids,workspaceId);
    }
    @GetMapping("/internal/v1/chat/profiles")
    public ResponseEntity<ApiResponse<List<UserProfileDto>>> chat(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value="X-Internal-Chat-Token",defaultValue="") String supplied,@RequestParam List<Long> ids) {
        if(token.isBlank() || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))
                || !active(Long.parseLong(jwt.getSubject()))) return denied();
        return read(ids,null);
    }
    private boolean active(long id) { return references.findUser(id).filter(u->u.getStatus()==UserStatus.ACTIVE).isPresent(); }
    private ResponseEntity<ApiResponse<List<UserProfileDto>>> read(List<Long> ids,Long space) {
        if(ids.isEmpty() || ids.size()>100 || ids.stream().anyMatch(id->id==null || id<=0))
            return ResponseEntity.badRequest().body(ApiResponse.fail("VALIDATION_ERROR","Invalid profile identifiers"));
        return ResponseEntity.ok().header("Cache-Control","no-store").body(ApiResponse.ok(profiles.findProfiles(ids.stream().distinct().toList(),space)));
    }
    private ResponseEntity<ApiResponse<List<UserProfileDto>>> denied() {
        return ResponseEntity.status(403).body(ApiResponse.fail("FORBIDDEN","Profile access denied"));
    }
}
