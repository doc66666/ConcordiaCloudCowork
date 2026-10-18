package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.model.dto.PresenceParticipantDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import com.concordia.cloudcowork.collaborationservice.service.DocumentPresenceService;
import io.netty.channel.Channel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * EventLoop 只更新本机最新值，独立有界线程池按文档合并、续租、读取共享快照。
 * Redis 只保留最多 32 个在线连接的最新状态，不是可靠业务事件，不进入 Outbox/SQL。
 */
@Service
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentPresenceServiceImpl implements DocumentPresenceService {
    private static final Logger log = LoggerFactory.getLogger(DocumentPresenceServiceImpl.class);
    private static final int MAX_PARTICIPANTS = 32;
    private final RedisTemplate<String, byte[]> redis;
    private final DocumentUpdateLogKeys keys;
    private final Executor workers;
    private final JsonMapper json = JsonMapper.builder().build();
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> script = new DefaultRedisScript<>();
    private final ConcurrentHashMap<Long, Room> rooms = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "document-presence"));
    private final long intervalMs;
    private final long leaseMs;

    // 内部连接状态必须持有 Channel；不把它序列化，也不让 DTO 携带 Netty 对象。
    private static class Participant {
        final Channel channel;
        volatile PresenceParticipantDto state;
        final AtomicBoolean deliveryPending = new AtomicBoolean();
        Participant(Channel channel, PresenceParticipantDto state) { this.channel = channel; this.state = state; }
    }
    private static class Room {
        final String generation;
        final ConcurrentHashMap<String, Participant> participants = new ConcurrentHashMap<>();
        final Set<String> removals = ConcurrentHashMap.newKeySet();
        final AtomicBoolean running = new AtomicBoolean();
        volatile Map<String, Object> snapshot;
        boolean failed;
        Room(String generation) { this.generation = generation; }
    }

    public DocumentPresenceServiceImpl(@Qualifier("documentLogRedisTemplate") RedisTemplate<String, byte[]> redis,
            DocumentUpdateLogKeys keys, @Qualifier("documentPresenceWorkers") Executor workers,
            @Value("${app.presence.interval-ms:500}") long intervalMs,
            @Value("${app.presence.lease-ms:15000}") long leaseMs) {
        if (intervalMs < 100 || intervalMs > 5000 || leaseMs < intervalMs * 3 || leaseMs > 60000) {
            throw new IllegalArgumentException("Presence interval 100..5000ms; lease 3 intervals..60000ms");
        }
        this.redis = redis; this.keys = keys; this.workers = workers;
        this.intervalMs = intervalMs; this.leaseMs = leaseMs;
        script.setLocation(new ClassPathResource("redis/sync-document-presence.lua"));
        script.setResultType(List.class);
    }

    @PostConstruct void start() {
        timer.scheduleWithFixedDelay(() -> rooms.forEach(this::submit), 0, intervalMs, TimeUnit.MILLISECONDS);
    }
    @PreDestroy void stop() { timer.shutdownNow(); }

    @Override public void register(long id, String generation, String connectionId, WsTicketDataDto identity, Channel channel) {
        var state = new PresenceParticipantDto();
        state.setConnectionId(connectionId); state.setUserId(identity.getUserId().toString());
        state.setClientInstanceId(identity.getClientInstanceId()); state.setGeneration(generation);
        rooms.compute(id, (key, current) -> {
            Room room = current == null || !current.generation.equals(generation) ? new Room(generation) : current;
            room.participants.put(connectionId, new Participant(channel, state));
            return room;
        });
    }

    @Override public void update(long id, String connectionId, String anchor, String head) {
        Room room = rooms.get(id);
        Participant participant = room == null ? null : room.participants.get(connectionId);
        if (participant == null) return;
        // 替换整个 DTO，worker 不会读到一半新 anchor、一半旧 head。
        var before = participant.state;
        var next = new PresenceParticipantDto();
        next.setConnectionId(before.getConnectionId()); next.setUserId(before.getUserId());
        next.setClientInstanceId(before.getClientInstanceId()); next.setGeneration(before.getGeneration());
        next.setAnchor(anchor); next.setHead(head); participant.state = next;
    }

    @Override public void unregister(long id, String connectionId) {
        rooms.computeIfPresent(id, (key, room) -> {
            if (room.participants.remove(connectionId) != null) room.removals.add(connectionId);
            return room;
        });
    }

    private void submit(long id, Room room) {
        if (!room.running.compareAndSet(false, true)) return;
        try { workers.execute(() -> sync(id, room)); }
        catch (RejectedExecutionException error) { room.running.set(false); } // 下一轮重试，不占用 Netty 线程。
    }

    private void sync(long id, Room room) {
        var removed = List.copyOf(room.removals);
        try {
            var local = room.participants.values().stream().filter(p -> p.channel.isActive())
                    .map(p -> p.state).limit(MAX_PARTICIPANTS).toList();
            var result = redis.execute(script, List.of(keys.presenceMembers(id), keys.presenceExpires(id), keys.generation(id)),
                    bytes(room.generation), bytes(leaseMs), bytes(MAX_PARTICIPANTS), json.writeValueAsBytes(local), json.writeValueAsBytes(removed));
            if (result == null || result.isEmpty()) throw new IllegalStateException("Missing presence response");
            if (!"OK".equals(string(result.getFirst()))) {
                publish(id, room, List.of(), false); // 正文自己的 generation 栅栏负责关闭旧连接。
            } else {
                var members = new ArrayList<PresenceParticipantDto>();
                for (int i = 2; i < result.size(); i++) members.add(json.readValue(string(result.get(i)), PresenceParticipantDto.class));
                members.sort(Comparator.comparing(PresenceParticipantDto::getConnectionId));
                publish(id, room, members, true);
            }
            room.removals.removeAll(removed);
            room.failed = false;
        } catch (Exception error) {
            if (!room.failed) log.warn("Document {} presence unavailable; reporting unknown presence and retrying", id, error);
            room.failed = true;
            publish(id, room, List.of(), false);
        } finally {
            rooms.computeIfPresent(id, (key, current) -> {
                if (current == room && room.participants.isEmpty() && room.removals.isEmpty()) return null;
                return current;
            });
            room.running.set(false);
        }
    }

    private void publish(long id, Room room, List<PresenceParticipantDto> members, boolean available) {
        if (rooms.get(id) != room) return;
        room.snapshot = Map.of("documentId", Long.toString(id), "participants", members, "available", available,
                "capacityReached", members.size() >= MAX_PARTICIPANTS, "limit", MAX_PARTICIPANTS, "leaseMs", leaseMs);
        room.participants.values().forEach(p -> {
            if (!p.deliveryPending.compareAndSet(false, true)) return;
            try {
                p.channel.eventLoop().execute(() -> {
                    try {
                        var ctx = p.channel.pipeline().context(RealtimeTextHandler.class);
                        if (ctx != null && !ctx.isRemoved() && rooms.get(id) == room) {
                            ((RealtimeTextHandler) ctx.handler()).presenceSnapshot(ctx, id, room.generation, room.snapshot);
                        }
                    } finally { p.deliveryPending.set(false); }
                });
            } catch (RejectedExecutionException ignored) { p.deliveryPending.set(false); }
        });
    }
    private static byte[] bytes(Object value) { return value.toString().getBytes(StandardCharsets.UTF_8); }
    private static String string(Object value) { return value instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : value.toString(); }
}
