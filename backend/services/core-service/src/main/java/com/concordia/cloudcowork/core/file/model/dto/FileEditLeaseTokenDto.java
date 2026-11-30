package com.concordia.cloudcowork.core.file.model.dto;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public class FileEditLeaseTokenDto {
    @NotNull private UUID token;
    public UUID getToken() { return token; }
    public void setToken(UUID token) { this.token = token; }
}
