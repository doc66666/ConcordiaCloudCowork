package com.concordia.cloudcowork.core.workspace.model.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Replace the editable workspace metadata using the version last read by the client. */
public class UpdateWorkspaceRequestDto {
    @NotBlank
    @Size(max = 120)
    private String name;

    @Size(max = 1000)
    private String description;

    @NotNull
    @Min(0)
    private Long rowVersion;

    public UpdateWorkspaceRequestDto() {
    }

    public UpdateWorkspaceRequestDto(String name, String description, Long rowVersion) {
        this.name = name;
        this.description = description;
        this.rowVersion = rowVersion;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Long getRowVersion() { return rowVersion; }
    public void setRowVersion(Long rowVersion) { this.rowVersion = rowVersion; }
}
