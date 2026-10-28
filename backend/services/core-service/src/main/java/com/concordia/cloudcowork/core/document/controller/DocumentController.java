package com.concordia.cloudcowork.core.document.controller;

import com.concordia.cloudcowork.core.document.exception.DocumentLockUnavailableException;
import com.concordia.cloudcowork.core.document.exception.DocumentTreeBusyException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentMoveDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentRenameDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.value.RedisPrefix;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import jakarta.validation.Valid;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.concurrent.TimeUnit;
import java.util.List;

@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/nodes")
public class DocumentController {
    private static final Logger log = LoggerFactory.getLogger(DocumentController.class);
    private final DocumentService documentService;
    private final RedissonClient redissonClient;
    private final long lockWaitMs;

    public DocumentController(DocumentService documentService, RedissonClient redissonClient,
            @Value("${app.redis-lock.wait-time-ms:1000}") long lockWaitMs) {
        if (lockWaitMs < 0) {
            throw new IllegalArgumentException("Lock wait time cannot be negative");
        }
        this.documentService = documentService;
        this.redissonClient = redissonClient;
        this.lockWaitMs = lockWaitMs;
    }
    @DeleteMapping("/{nodeId}")
    public ApiResponse<Boolean> deleteNode(
            @PathVariable Long workspaceId,
            @PathVariable Long nodeId,
            @RequestParam Long rowVersion,
            @AuthenticationPrincipal Jwt jwt) {
        RLock lock = acquireWorkspaceTreeLock(workspaceId);
        try {
            return ApiResponse.ok(documentService.deleteNode(userId(jwt), workspaceId, nodeId, rowVersion));
        } finally {
            releaseWorkspaceTreeLock(lock, workspaceId);
        }
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<DocumentNode> createNode(
            @PathVariable Long workspaceId,
            @Valid @RequestBody DocumentCreateDto documentCreateDto,
            @AuthenticationPrincipal Jwt jwt) {
        if (documentCreateDto.getType() == DocumentNodeType.FILE) {
            throw new InvalidDocumentRequestException("Use the multipart file upload endpoint");
        }
        RLock lock = acquireWorkspaceTreeLock(workspaceId);
        // 调用 Spring 事务代理：返回/抛异常前已完成提交/回滚，之后才能解锁。
        try {
            return ApiResponse.ok(documentService.createNode(userId(jwt), workspaceId, documentCreateDto));
        } finally {
            releaseWorkspaceTreeLock(lock, workspaceId);
        }
    }
    @PatchMapping("/{nodeId}/parent")
    public ApiResponse<DocumentNode> moveNode(
            @PathVariable Long workspaceId,
            @PathVariable Long nodeId,
            @Valid @RequestBody DocumentMoveDto request,
            @AuthenticationPrincipal Jwt jwt) {

        RLock lock = acquireWorkspaceTreeLock(workspaceId);
        try {
            DocumentNode node = documentService.moveNode(
                    userId(jwt), workspaceId, nodeId, request);

            return ApiResponse.ok(node);
        } finally {
            releaseWorkspaceTreeLock(lock, workspaceId);
        }
    }
    @PatchMapping("/{nodeId}/name")
    public ApiResponse<DocumentNode> renameNode(
            @PathVariable Long workspaceId,
            @PathVariable Long nodeId,
            @Valid @RequestBody DocumentRenameDto request,
            @AuthenticationPrincipal Jwt jwt) {
        RLock lock = acquireWorkspaceTreeLock(workspaceId);
        try {
            return ApiResponse.ok(documentService.renameNode(userId(jwt), workspaceId, nodeId, request));
        } finally {
            releaseWorkspaceTreeLock(lock, workspaceId);
        }
    }

    private RLock acquireWorkspaceTreeLock(Long workspaceId) {
        try {
            RLock lock = redissonClient.getLock(RedisPrefix.workspaceTreeLock(workspaceId));
            // 两个参数：等待上限，不指定固定租期，使用 watchdog 自动续期。
            if (!lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)) {
                throw new DocumentTreeBusyException();
            }
            return lock;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DocumentLockUnavailableException(e);
        } catch (RedisException e) {
            log.error("Cannot acquire document tree lock for workspace {}", workspaceId, e);
            // Redis 故障时不绕过锁执行写操作。
            throw new DocumentLockUnavailableException(e);
        }
    }

    private void releaseWorkspaceTreeLock(RLock lock, Long workspaceId) {
        try {
            // 原子校验当前持有者后解锁；解锁失败不能覆盖已提交结果或原始业务异常。
            lock.unlock();
        } catch (IllegalMonitorStateException | RedisException e) {
            log.error("Document tree lock release failed for workspace {}; transaction already finished",
                    workspaceId, e);
        }
    }
    @GetMapping
    public ApiResponse<List<DocumentNode>> listChildren(
            @PathVariable Long workspaceId,
            @RequestParam(required = false) Long parentId,
            @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "50") int limit,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(documentService.listChildren(userId(jwt), workspaceId, parentId, afterId, limit));
    }

    private Long userId(Jwt jwt){
        return Long.valueOf(jwt.getSubject());
    }
}
