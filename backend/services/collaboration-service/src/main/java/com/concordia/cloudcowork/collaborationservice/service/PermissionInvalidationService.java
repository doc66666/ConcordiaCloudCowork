package com.concordia.cloudcowork.collaborationservice.service;

import com.concordia.cloudcowork.collaborationservice.model.dto.PermissionChangedEventDto;

import java.util.concurrent.CompletableFuture;

public interface PermissionInvalidationService {
    /**
     * 输入是已校验的事件；返回的 Future 表示本次本机失效任务全部完成。
     * 完成指停止业务操作和清理会话，不要求等待 WebSocket 关闭握手结束。
     * 正式消费接入前还须补齐权限版本判断和 JOIN 竞态处理。
     */
    CompletableFuture<Void> invalidate(PermissionChangedEventDto event);
}
