package com.concordia.cloudcowork.collaborationservice.service;

import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import java.util.concurrent.CompletableFuture;

public interface DocumentUpdateBroadcastService {
    /**
     * 仅向本机的文档参与者派送。调用者负责同文档顺序、历史同步及批量背压。
     * 返回全部目标写操作结束的 Future；不修改节点游标，不代表浏览器已应用。
     */
    CompletableFuture<Void> broadcast(ServerUpdateDto update);
}
