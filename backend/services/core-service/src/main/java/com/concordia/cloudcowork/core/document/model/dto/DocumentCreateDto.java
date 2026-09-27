package com.concordia.cloudcowork.core.document.model.dto;

import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public final class DocumentCreateDto {
    @Positive
    private Long parentId;
    @NotBlank
    @Size(max = 255)
    private String name;
    @NotNull
    private DocumentNodeType type;
    public DocumentCreateDto(Long parentId, String name, DocumentNodeType type) {
        this.parentId = parentId;
        this.name = name;
        this.type = type;

    }
    public DocumentCreateDto(){}

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Long getParentId() {
        return parentId;
    }

    public void setParentId(Long parentId) {
        this.parentId = parentId;
    }

    public DocumentNodeType getType() {
        return type;
    }

    public void setType(DocumentNodeType type) {
        this.type = type;
    }
}
