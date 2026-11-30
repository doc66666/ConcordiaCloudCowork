package com.concordia.cloudcowork.collaborationservice.service;

import io.netty.channel.Channel;

import java.util.List;

/** 当前实例的已鉴权 WebSocket 连接索引，覆盖等待 JOIN 与已 JOIN 的连接。 */
public interface ConnectionRegistryService {
    List<Channel> findWorkspaceConnections(long workspaceId);
    List<Channel> findSessionConnections(String sessionId);
    void recordWorkspaceVersion(long workspaceId, long version);
    void recordSessionRevoked(String sessionId);
    boolean isSessionRevoked(String sessionId);
    /** 握手成功后，在连接自己的 EventLoop 调用；重复注册同一 Channel 幂等。 */
    void register(long workspaceId, long userId, Channel channel);

    /** channelInactive 时清理这一条连接的索引；重复移除安全，不负责关闭连接或批量撤权。 */
    void unregisterConnection(long workspaceId, long userId, Channel channel);

    /** 返回本机匹配连接的列表副本，无连接时为空；查询结果不代表权限仍然有效。 */
    List<Channel> findConnections(long workspaceId, long userId);

    /** 记录本机收到的该空间用户的最高变更版本，返回更新后的最高值；不代表消息已处理完成。 */
    long recordChangeVersion(long workspaceId, long userId, long version);

    /** 返回本机已收到的最高变更版本；0 表示尚未收到，不代表用户有权限。 */
    long getChangeVersion(long workspaceId, long userId);
}
