package com.concordia.cloudcowork.collaborationservice.service;

import java.util.concurrent.CompletableFuture;

public interface DocumentUpdateSyncService {
    /**
     * 本节点针对一篇文档执行一轮读取与广播，不自行启动循环。
     * 成功返回本轮最后完成的 serverSeq；空批返回 afterServerSeq。
     * 任一更新派送失败则 Future 异常，调用者保留原节点游标重试。
     * 参与接收的连接必须先安装快照；追赶与实时共用此循环，编辑门控由 Handler 维护。
     * 浏览器的实际应用进度独立维护。
     */
    CompletableFuture<Long> syncOnce(long documentId, long afterServerSeq, int batchSize);
}
