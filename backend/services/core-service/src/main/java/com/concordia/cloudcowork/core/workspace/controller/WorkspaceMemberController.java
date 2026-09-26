package com.concordia.cloudcowork.core.workspace.controller;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.model.dto.UpdateMemberRoleRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.service.WorkspaceMemberService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/members")
public class WorkspaceMemberController {
    private final WorkspaceMemberService memberService;

    public WorkspaceMemberController(WorkspaceMemberService memberService) {
        this.memberService = memberService;
    }

    @GetMapping
    public ApiResponse<List<WorkspaceMember>> list(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return ApiResponse.ok(memberService.listMembers(userId(jwt), workspaceId, limit, offset));
    }

    @GetMapping("/{userId}")
    public ApiResponse<WorkspaceMember> get(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @PathVariable Long userId) {
        return ApiResponse.ok(memberService.getMember(userId(jwt), workspaceId, userId));
    }

    @PatchMapping("/{userId}")
    public ApiResponse<WorkspaceMember> updateRole(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @PathVariable Long userId,
            @Valid @RequestBody UpdateMemberRoleRequestDto request) {
        return ApiResponse.ok(memberService.updateRole(
                userId(jwt), workspaceId, userId, request.getRole()));
    }

    @DeleteMapping("/{userId}")
    public ApiResponse<Boolean> remove(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @PathVariable Long userId) {
        return ApiResponse.ok(memberService.removeMember(userId(jwt), workspaceId, userId));
    }

    private Long userId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
