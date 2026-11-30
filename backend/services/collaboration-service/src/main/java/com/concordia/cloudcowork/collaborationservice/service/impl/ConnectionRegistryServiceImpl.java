package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.service.ConnectionRegistryService;
import io.netty.channel.Channel;
import io.netty.channel.ChannelId;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** 按空间和用户分组的本机连接索引；注册和清理使用同一外层 key 的原子计算。 */
@Service
public class ConnectionRegistryServiceImpl implements ConnectionRegistryService {
    private final ConcurrentHashMap<String, ConcurrentHashMap<ChannelId, Channel>> connections =
            new ConcurrentHashMap<>();
    // 与连接分组分开保留：最后一条连接退出时仍要记住撤权事件，供晚到/新 JOIN 复核。
    private final ConcurrentHashMap<String, Long> changeVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ConcurrentHashMap<ChannelId, Channel>> workspaces = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<ChannelId, Channel>> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> workspaceVersions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> revokedSessions = new ConcurrentHashMap<>();

    @Override public List<Channel> findWorkspaceConnections(long workspaceId) {
        var group = workspaces.get(workspaceId); return group == null ? List.of() : new ArrayList<>(group.values());
    }
    @Override public List<Channel> findSessionConnections(String sid) {
        var group = sessions.get(sid); return group == null ? List.of() : new ArrayList<>(group.values());
    }
    @Override public void recordWorkspaceVersion(long workspaceId, long version) { workspaceVersions.merge(workspaceId, version, Math::max); }
    @Override public void recordSessionRevoked(String sid) {
        long now = System.nanoTime();
        revokedSessions.entrySet().removeIf(e -> e.getValue() < now);
        // Covers in-flight authorization and ticket lifetime (JOIN deadline 5s, ticket <=60s).
        // Future JOINs and periodic checks use authoritative Core state; this is not its replacement.
        revokedSessions.put(sid, now + java.util.concurrent.TimeUnit.MINUTES.toNanos(2));
    }
    @Override public boolean isSessionRevoked(String sid) { return sid != null && revokedSessions.getOrDefault(sid, 0L) > System.nanoTime(); }
    private static String sid(Channel channel) {
        var identity = channel.attr(com.concordia.cloudcowork.collaborationservice.handler.WsTicketHandshakeHandler.IDENTITY).get();
        return identity == null ? null : identity.getSessionId();
    }
    private static <K> void add(ConcurrentHashMap<K, ConcurrentHashMap<ChannelId, Channel>> index, K key, Channel channel) {
        index.compute(key, (k, group) -> { if (group == null) group = new ConcurrentHashMap<>(); group.put(channel.id(), channel); return group; });
    }
    private static <K> void remove(ConcurrentHashMap<K, ConcurrentHashMap<ChannelId, Channel>> index, K key, Channel channel) {
        index.computeIfPresent(key, (k, group) -> { group.remove(channel.id()); return group.isEmpty() ? null : group; });
    }

    @Override
    public void register(long workspaceId, long userId, Channel channel) {
        if(!channel.isActive()){
            return;
        }
        connections.compute(key(workspaceId,userId),(key,oldValue)->{
            if(oldValue==null){
                ConcurrentHashMap<ChannelId, Channel> map = new ConcurrentHashMap<>();
                map.put(channel.id(),channel);
                return map;
            }
            oldValue.put(channel.id(),channel);
            return  oldValue;
        });
        add(workspaces, workspaceId, channel);
        if (sid(channel) != null) add(sessions, sid(channel), channel);
    }

    @Override
    public void unregisterConnection(long workspaceId, long userId, Channel channel) {
        remove(workspaces, workspaceId, channel);
        if (sid(channel) != null) remove(sessions, sid(channel), channel);
        connections.computeIfPresent(key(workspaceId, userId), (k, group) -> {
            group.remove(channel.id());
            return group.isEmpty() ? null : group;
        });
    }

    @Override
    public List<Channel> findConnections(long workspaceId, long userId) {
        ConcurrentHashMap<ChannelId, Channel> group = connections.get(key(workspaceId, userId));
        if (group == null) {
            return List.of();
        }
        return new ArrayList<>(group.values());
    }

    @Override
    public long recordChangeVersion(long workspaceId, long userId, long version) {
        if (version <= 0) {
            throw new IllegalArgumentException("Change version must be greater than 0");
        }
        return changeVersions.merge(key(workspaceId, userId), version, Math::max);
    }

    @Override
    public long getChangeVersion(long workspaceId, long userId) {
        return Math.max(changeVersions.getOrDefault(key(workspaceId, userId), 0L), workspaceVersions.getOrDefault(workspaceId, 0L));
    }

    private static String key(long workspaceId, long userId) {
        return workspaceId + ":" + userId;
    }
}
