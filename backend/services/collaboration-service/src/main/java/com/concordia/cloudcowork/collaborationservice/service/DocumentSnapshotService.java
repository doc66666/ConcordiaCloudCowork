package com.concordia.cloudcowork.collaborationservice.service;

import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;

public interface DocumentSnapshotService {
    void compactOnce(long documentId);

    /** 恢复专用：调用者持有 state 行锁；合并到 durableSeq，不改变数据库水位。 */
    byte[] materializeDurable(long documentId, DocumentSnapshot snapshot);
}
