package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeBinaryCodec;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSessionService;
import com.concordia.cloudcowork.collaborationservice.service.DocumentUpdateBroadcastService;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Stage.*;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Outcome.*;
import io.netty.channel.Channel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentUpdateBroadcastServiceImpl implements DocumentUpdateBroadcastService {
    private final DocumentSessionService sessions;
    private final long sendTimeoutMs;
    private DocumentMetrics metrics = DocumentMetrics.NOOP;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMetrics(DocumentMetrics metrics) { this.metrics = metrics; }

    public DocumentUpdateBroadcastServiceImpl(DocumentSessionService sessions,
                                              @Value("${app.document-log.delivery-timeout-ms:5000}") long sendTimeoutMs) {
        if (sendTimeoutMs <= 0) throw new IllegalArgumentException("Delivery timeout must be positive");
        this.sessions = sessions;
        this.sendTimeoutMs = sendTimeoutMs;
    }

    @Override
    public CompletableFuture<Void> broadcast(ServerUpdateDto update) {
        // 只编码一次。更新对象和 packet 在异步交接后都不得修改。
        byte[] packet = RealtimeBinaryCodec.encodeServerUpdate(update);
        List<CompletableFuture<Void>> sends = new ArrayList<>();
        List<Channel> participants = sessions.findParticipants(update.getDocumentId());
        for (var channel : participants) {
            // 这里只是提前过滤；提交任务后，sendToChannel 仍在 EventLoop 复核状态。
            if (channel.isActive()) {
                sends.add(sendToChannel(channel, update.getDocumentId(), packet, update.getGeneration()));
            }
        }
        // 不按 userId 排除发送者：来源连接也接收同一日志流，方便客户端维护连续 serverSeq。
        // 不在这里推进读取游标，不调用 join()/get()，不逐连接重新查询权限。
        return CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new));
    }

    /**
     * 将单连接发送调度到它自己的 EventLoop，连接状态变化与发送在同一线程串行执行。
     */
    private CompletableFuture<Void> sendToChannel(Channel channel, long documentId, byte[] packet, String generation) {
        var completion = new CompletableFuture<Void>();
        long submitted = System.nanoTime();
        try {
            channel.eventLoop().execute(() -> {
                long started = System.nanoTime();
                metrics.stageDuration(BROADCAST_QUEUE, SUCCESS, started - submitted);
                // 包含状态复核/编码后写出/超时；ChannelFuture 完成不等于浏览器已应用。
                completion.whenComplete((ignored, error) -> metrics.stageDuration(
                        BROADCAST_WRITE, error == null ? SUCCESS : FAILURE, System.nanoTime() - started));
                if (!channel.isActive()) {
                    completion.complete(null);
                    return;
                }
                try {
                    var context = channel.pipeline().context(RealtimeTextHandler.class);
                    if (context == null) throw new IllegalStateException("Realtime delivery handler is missing");
                    var timeout = channel.eventLoop().schedule(() -> {
                        if (completion.completeExceptionally(new TimeoutException("Document delivery timed out")))
                            channel.close();
                    }, sendTimeoutMs, TimeUnit.MILLISECONDS);
                    completion.whenComplete((ignored, failure) -> timeout.cancel(false));
                    var handler = (RealtimeTextHandler) context.handler();
                    handler.sendDocumentUpdate(context, documentId, packet, generation).addListener(sent -> {
                        if (sent.isSuccess()) completion.complete(null);
                        else completion.completeExceptionally(sent.cause() != null ? sent.cause()
                                : new IllegalStateException("Document delivery did not succeed"));
                    });
                } catch (RuntimeException e) {
                    channel.close();
                    completion.completeExceptionally(e);
                }
            });
        } catch (RuntimeException e) {
            metrics.stageDuration(BROADCAST_QUEUE, REJECTED, System.nanoTime() - submitted);
            channel.close();
            completion.completeExceptionally(e);
        }
        return completion;
    }
}
