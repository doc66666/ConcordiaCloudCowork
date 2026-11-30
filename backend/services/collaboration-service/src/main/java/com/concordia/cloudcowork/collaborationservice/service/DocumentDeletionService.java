package com.concordia.cloudcowork.collaborationservice.service;

import java.util.concurrent.CompletableFuture;

public interface DocumentDeletionService {
    /** 成功表示永久墓碑 + Redis 禁写已生效，且本机连接已执行关闭动作；正文后台分批清理。 */
    CompletableFuture<Void> delete(long documentId);
    void cleanupOnce(long documentId);
}
