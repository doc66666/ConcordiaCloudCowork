package com.concordia.cloudcowork.core.document.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** 客户端标识只用于关联设备/编辑器实例，不是身份或权限凭证。 */
public class CreateWsTicketDto {
    public static final String UUID_PATTERN =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    @NotBlank
    @Pattern(regexp = UUID_PATTERN)
    private String deviceId;

    @NotBlank
    @Pattern(regexp = UUID_PATTERN)
    private String clientInstanceId;

    public String getDeviceId() { return deviceId; }
    public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
}
