package com.concordia.cloudcowork.core.workspace.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public class UpdateMemberRoleRequestDto {
    @NotBlank
    @Pattern(regexp = "ADMIN|EDITOR|VIEWER")
    private String role;

    public UpdateMemberRoleRequestDto() {
    }

    public UpdateMemberRoleRequestDto(String role) {
        this.role = role;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }
}
