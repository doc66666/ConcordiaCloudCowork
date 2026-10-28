package com.concordia.cloudcowork.core.file.model.dto;

import com.concordia.cloudcowork.core.file.model.enums.FileEditMode;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public class FileEditLeaseAcquireDto {
    @NotNull private UUID clientId;
    @NotNull private FileEditMode mode;
    public UUID getClientId() { return clientId; }
    public void setClientId(UUID clientId) { this.clientId = clientId; }
    public FileEditMode getMode() { return mode; }
    public void setMode(FileEditMode mode) { this.mode = mode; }
}
