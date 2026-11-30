package com.concordia.cloudcowork.core.shared.service.impl;

import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.service.PermissionOutboxService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class PermissionOutboxServiceImpl implements PermissionOutboxService {

    private final PermissionOutboxMapper mapper;
    private final int leaseSeconds;

    public PermissionOutboxServiceImpl(
            PermissionOutboxMapper mapper,
            @Value("${outbox.lease-seconds:30}") int leaseSeconds) {
        if (leaseSeconds <= 0) {
            throw new IllegalArgumentException("leaseSeconds must be greater than 0");
        }
        this.mapper = mapper;
        this.leaseSeconds = leaseSeconds;
    }

    @Override
    @Transactional
    public List<PermissionOutboxEvent> claimBatch(int batchSize) {
        if (batchSize < 1 || batchSize > 100) {
            throw new IllegalArgumentException("batchSize must be between 1 and 100");
        }
        // RETURNING 已提供数据库更新后的实体，不再逐条更新、回查或复制列表。
        // 异常直接向外抛出，由 Spring 回滚；消息发送必须放在领取事务提交之后。
        return mapper.claimBatch(batchSize, leaseSeconds);
    }

    @Override
    @Transactional
    public boolean markPublished(UUID eventId, UUID claimToken) {
        Objects.requireNonNull(eventId, "eventId is required");
        Objects.requireNonNull(claimToken, "claimToken is required");
        return mapper.markPublished(eventId, claimToken) == 1;
    }

    @Override
    @Transactional
    public boolean scheduleRetry(UUID eventId, UUID claimToken, int delaySeconds) {
        Objects.requireNonNull(eventId, "eventId is required");
        Objects.requireNonNull(claimToken, "claimToken is required");
        if (delaySeconds <= 0) {
            throw new IllegalArgumentException("delaySeconds must be greater than 0");
        }
        return mapper.scheduleRetry(eventId, claimToken, delaySeconds) == 1;
    }
}
