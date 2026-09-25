package com.concordia.cloudcowork.core.workspace.controller;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import com.concordia.cloudcowork.core.workspace.model.dto.CreateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.dto.UpdateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/workspaces")
public class WorkspaceController {

    private final WorkSpaceService workSpaceService;

    public WorkspaceController(WorkSpaceService workSpaceService) {
        this.workSpaceService = workSpaceService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Workspace> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreateWorkspaceRequestDto request,
            HttpServletResponse response) {
        Workspace workspace = workSpaceService.createWorkspace(userId(jwt), request);
        response.setHeader(HttpHeaders.LOCATION, "/api/v1/workspaces/" + workspace.getId());
        return ApiResponse.ok(workspace);
    }

    @GetMapping
    public ApiResponse<List<Workspace>> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return ApiResponse.ok(workSpaceService.listWorkspaces(userId(jwt), limit, offset));
    }

    @GetMapping("/{workspaceId}")
    public ApiResponse<Workspace> get(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId) {
        return ApiResponse.ok(workSpaceService.getWorkspace(userId(jwt), workspaceId));
    }

    @PutMapping("/{workspaceId}")
    public ApiResponse<Workspace> update(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId,
            @Valid @RequestBody UpdateWorkspaceRequestDto request) {
        return ApiResponse.ok(workSpaceService.updateWorkspace(userId(jwt), workspaceId, request));
    }

    @DeleteMapping("/{workspaceId}")
    public ApiResponse<Boolean> archive(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long workspaceId) {
        return ApiResponse.ok(workSpaceService.archiveWorkspace(userId(jwt), workspaceId));
    }

    private Long userId(Jwt jwt) {
        return Long.valueOf(jwt.getSubject());
    }
}
