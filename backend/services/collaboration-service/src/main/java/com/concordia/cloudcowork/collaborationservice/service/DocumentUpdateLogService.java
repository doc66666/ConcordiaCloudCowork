package com.concordia.cloudcowork.collaborationservice.service;

import com.concordia.cloudcowork.collaborationservice.model.dto.ClientUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentUpdateAppendResultDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentWatermarksDto;
import java.util.List;

public interface DocumentUpdateLogService {
    /** 阻塞 Redis I/O；由独立业务线程池调用，不允许在 Netty EventLoop 调用。 */
    DocumentUpdateAppendResultDto append(ClientUpdateDto update);

    /**
     * 阻塞 Redis I/O。读取 afterServerSeq 之后的连续日志，一批最多 8 条，不修改读取游标。
     * 只读取已登记到 head 的记录；缺口/历史裁剪抛 RESYNC_REQUIRED，不能跳过缺失编号。
     * 当前为非长轮询读取，由后台有界循环调用，不能在 EventLoop 调用。
     */
    List<ServerUpdateDto> readAfter(long documentId, long afterServerSeq, int batchSize);

    /** 归档专用：最多 64 条，并截取 payload 字节预算内的连续前缀；实时同步仍最多 8 条。 */
    List<ServerUpdateDto> readForArchive(long documentId, long afterServerSeq, int batchSize, int maxBytes);

    Long head(long documentId);
    /** 单次 MGET 原子读取同 slot 的三项状态，不跨多个往返拼凑不同代次的水位。 */
    DocumentWatermarksDto watermarks(long documentId);
    String generation(long documentId);
    long archived(long documentId);
    /** 以下恢复方法只允许在 PostgreSQL 对应文档行锁内、且 head 缺失时调用。 */
    void beginRecovery(long documentId);
    void restore(ServerUpdateDto update, boolean includePayload);
    void finishRecovery(long documentId, long archivedSeq);
    void markArchived(long documentId, long sequence);
    /** 在文档 PG 行锁内隔离旧日志并阻止旧连接追加；证据 key 不自动过期。 */
    void quarantine(long documentId, String recoveryId);
    /** 原子设置永久禁写代次并清理正文 key；保留 generation 墓碑，不设置 TTL。 */
    void deleteDocument(long documentId);
}
