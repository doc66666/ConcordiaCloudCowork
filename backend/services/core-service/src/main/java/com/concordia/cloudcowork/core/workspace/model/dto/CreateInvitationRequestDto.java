package com.concordia.cloudcowork.core.workspace.model.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public class CreateInvitationRequestDto {
    @NotBlank
    @Email
    @Size(max = 254)
    private String email;

    @NotBlank
    @Pattern(regexp = "ADMIN|EDITOR|VIEWER")
    private String role;

    @NotNull
    @Min(1)
    @Max(720)
    private Integer expiresInHours = 168;

    public CreateInvitationRequestDto() {
    }

    public CreateInvitationRequestDto(String email, String role, Integer expiresInHours) {
        this.email = email;
        this.role = role;
        this.expiresInHours = expiresInHours;
    }

    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public Integer getExpiresInHours() { return expiresInHours; }
    public void setExpiresInHours(Integer expiresInHours) { this.expiresInHours = expiresInHours; }
}
