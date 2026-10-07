package com.concordia.cloudcowork.core.shared.service;

import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;

import java.util.List;
import java.util.UUID;

public interface PermissionOutboxService {

    /** 最多领取 1～100 条，返回更新后的实体；无任务时为空列表，不保证返回顺序。 */
    List<PermissionOutboxEvent> claimBatch(int batchSize);

    /** MQ 已确认发送后调用；false 表示条件不再匹配，数据库异常直接抛出。 */
    boolean markPublished(UUID eventId, UUID claimToken);

    /** 延后重新领取；delaySeconds 必须为正数，false 表示领取凭证或状态不再匹配。 */
    boolean scheduleRetry(UUID eventId, UUID claimToken, int delaySeconds);
}
