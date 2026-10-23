package com.concordia.cloudcowork.core.chat;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

/** 稳定的恢复结果，不携带正文、错误堆栈或客户端提供的空间 ID。 */
public class RecoveryNotificationDto {
    @NotNull private UUID recoveryId;
    @NotNull @Pattern(regexp = "DEGRADED|FAILED") private String status;
    public UUID getRecoveryId() { return recoveryId; }
    public void setRecoveryId(UUID recoveryId) { this.recoveryId = recoveryId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}
