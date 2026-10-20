package com.concordia.cloudcowork.core.document.model.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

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

    /** 仅影响本次路由，不改变权限、不全局下线节点；绝不发送含 ticket 的 URL。 */
    @Size(max=3)
    private List<@NotBlank @Size(max=512) String> failedEndpoints;
    public List<String> getFailedEndpoints() { return failedEndpoints; }
    public void setFailedEndpoints(List<String> failedEndpoints) { this.failedEndpoints=failedEndpoints; }

    public String getDeviceId() { return deviceId; }
    public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
    public String getClientInstanceId() { return clientInstanceId; }
    public void setClientInstanceId(String clientInstanceId) { this.clientInstanceId = clientInstanceId; }
}
