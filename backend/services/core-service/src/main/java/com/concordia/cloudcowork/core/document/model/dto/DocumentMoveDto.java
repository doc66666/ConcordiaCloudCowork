package com.concordia.cloudcowork.core.document.model.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/** 移动同一空间内的节点；目标父目录为空表示移到空间根目录。 */
public class DocumentMoveDto {
    @Positive
    private Long targetParentId;

    @NotNull
    @PositiveOrZero
    private Long rowVersion;

    public DocumentMoveDto() {
    }

    public DocumentMoveDto(Long targetParentId, Long rowVersion) {
        this.targetParentId = targetParentId;
        this.rowVersion = rowVersion;
    }

    public Long getTargetParentId() {
        return targetParentId;
    }

    public void setTargetParentId(Long targetParentId) {
        this.targetParentId = targetParentId;
    }

    public Long getRowVersion() {
        return rowVersion;
    }

    public void setRowVersion(Long rowVersion) {
        this.rowVersion = rowVersion;
    }
}
