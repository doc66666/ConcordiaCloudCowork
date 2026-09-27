package com.concordia.cloudcowork.core.document.controller;

import com.concordia.cloudcowork.core.document.exception.DocumentLockUnavailableException;
import com.concordia.cloudcowork.core.document.exception.DocumentTreeBusyException;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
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
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<DocumentNode> createNode(
            @PathVariable Long workspaceId,
            @Valid @RequestBody DocumentCreateDto documentCreateDto,
            @AuthenticationPrincipal Jwt jwt) {
        String key = RedisPrefix.workspaceTreeLock(workspaceId);
        RLock lock = redissonClient.getLock(key);
        try {
            // 两个参数：等待上限，不指定固定租期，使用 watchdog 自动续期。
            if (!lock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS)) {
                throw new DocumentTreeBusyException();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DocumentLockUnavailableException(e);
        } catch (RedisException e) {
            log.error("Cannot acquire document tree lock for workspace {}", workspaceId, e);
            // Redis 故障时不绕过锁执行写操作。
            throw new DocumentLockUnavailableException(e);
        }
        // 已成功获取锁。这里调用的是 Spring 事务代理，返回/抛异常前事务已完成提交/回滚。
        try {
            DocumentNode node = documentService.createNode(userId(jwt), workspaceId, documentCreateDto);
            return ApiResponse.ok(node);
        } finally {
            try {
                // Redisson 原子校验持有者后解锁；不要先 isLocked() 再删除，更不能 forceUnlock()。
                lock.unlock();
            } catch (IllegalMonitorStateException | RedisException e) {
                // 事务已结束；解锁异常不能伪装成插入失败，诱导客户端重试创建。
                log.error("Document tree lock release failed for workspace {}; transaction already finished",
                        workspaceId, e);
            }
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
