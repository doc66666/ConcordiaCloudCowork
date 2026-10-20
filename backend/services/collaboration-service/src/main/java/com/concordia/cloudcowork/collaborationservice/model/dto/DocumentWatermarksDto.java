package com.concordia.cloudcowork.collaborationservice.model.dto;

/** 同一时刻读出的日志代次、接收进度和持久化进度；不是正文或权限缓存。 */
public final class DocumentWatermarksDto {
    private final String generation;
    private final long head;
    private final long archived;

    public DocumentWatermarksDto(String generation, long head, long archived) {
        this.generation = generation;
        this.head = head;
        this.archived = archived;
    }
    public String getGeneration() { return generation; }
    public long getHead() { return head; }
    public long getArchived() { return archived; }
}
