package com.concordia.cloudcowork.core.file.controller;

import com.concordia.cloudcowork.core.file.model.dto.FileEditLeaseAcquireDto;
import com.concordia.cloudcowork.core.file.model.dto.FileEditLeaseTokenDto;
import com.concordia.cloudcowork.core.file.model.entity.FileEditLease;
import com.concordia.cloudcowork.core.file.service.FileEditLeaseService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/files/{nodeId}/edit-lease")
public class FileEditLeaseController {
    private final FileEditLeaseService leases;
    public FileEditLeaseController(FileEditLeaseService leases) { this.leases=leases; }

    @PostMapping
    public ApiResponse<FileEditLease> acquire(@PathVariable long workspaceId,@PathVariable long nodeId,
            @Valid @RequestBody FileEditLeaseAcquireDto body,@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(leases.acquire(Long.parseLong(jwt.getSubject()),workspaceId,nodeId,body.getClientId(),body.getMode()));
    }
    @PutMapping
    public ApiResponse<FileEditLease> renew(@PathVariable long workspaceId,@PathVariable long nodeId,
            @Valid @RequestBody FileEditLeaseTokenDto body,@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(leases.renew(Long.parseLong(jwt.getSubject()),workspaceId,nodeId,body.getToken()));
    }
    @DeleteMapping
    public ApiResponse<Boolean> release(@PathVariable long workspaceId,@PathVariable long nodeId,
            @RequestParam UUID token,@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(leases.release(Long.parseLong(jwt.getSubject()),workspaceId,nodeId,token));
    }
}
