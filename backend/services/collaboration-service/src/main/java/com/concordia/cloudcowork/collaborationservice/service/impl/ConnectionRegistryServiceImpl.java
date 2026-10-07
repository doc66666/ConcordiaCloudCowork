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
    }

    @Override
    public void unregisterConnection(long workspaceId, long userId, Channel channel) {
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
        return changeVersions.getOrDefault(key(workspaceId, userId), 0L);
    }

    private static String key(long workspaceId, long userId) {
        return workspaceId + ":" + userId;
    }
}
