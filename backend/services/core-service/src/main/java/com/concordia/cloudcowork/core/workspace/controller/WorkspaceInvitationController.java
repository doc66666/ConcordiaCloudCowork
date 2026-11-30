package com.concordia.cloudcowork.core.workspace.controller;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.model.dto.CreateInvitationRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;
import com.concordia.cloudcowork.core.workspace.service.WorkspaceInvitationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class WorkspaceInvitationController {
    private final WorkspaceInvitationService invitationService;

    public WorkspaceInvitationController(WorkspaceInvitationService invitationService) {
        this.invitationService = invitationService;
    }

    @PostMapping("/api/v1/workspaces/{workspaceId}/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<WorkspaceInvitation> create(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @Valid @RequestBody CreateInvitationRequestDto request) {
        WorkspaceInvitation invitation = invitationService.createInvitation(
                userId(jwt), workspaceId, request);
        return ApiResponse.ok(invitation);
    }

    @DeleteMapping("/api/v1/workspaces/{workspaceId}/invitations/{invitationId}")
    public ApiResponse<Boolean> revoke(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @PathVariable UUID invitationId) {
        return ApiResponse.ok(invitationService.revokeInvitation(
                userId(jwt), workspaceId, invitationId));
    }
    @PostMapping("/api/v1/invitations/{invitationId}/accept")
    public ApiResponse<Boolean> accept(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID invitationId) {
        return ApiResponse.ok(invitationService.acceptInvitation(userId(jwt), invitationId));
    }

    @GetMapping("/api/v1/invitations/{invitationId}")
    public ApiResponse<WorkspaceInvitation> detail(@AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID invitationId) {
        return ApiResponse.ok(invitationService.getInvitation(userId(jwt), invitationId));
    }

    @PostMapping("/api/v1/invitations/{invitationId}/decline")
    public ApiResponse<Boolean> decline(@AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID invitationId) {
        return ApiResponse.ok(invitationService.declineInvitation(userId(jwt), invitationId));
    }

    private Long userId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
