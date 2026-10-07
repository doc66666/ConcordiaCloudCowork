package com.concordia.cloudcowork.collaborationservice.model.entity;

import io.netty.channel.Channel;
import io.netty.channel.ChannelId;
import java.util.concurrent.ConcurrentHashMap;

/** 当前 JVM 内的一篇文档的在线连接集合；不保存文档内容，不写数据库。 */
public class DocumentSession {
    private final long documentId;
    private final ConcurrentHashMap<ChannelId, Channel> participants = new ConcurrentHashMap<>();

    public DocumentSession(long documentId) { this.documentId = documentId; }
    public long getDocumentId() { return documentId; }
    public void add(Channel channel) { participants.put(channel.id(), channel); }
    public void remove(Channel channel) { participants.remove(channel.id(), channel); }
    public int participantCount() { return participants.size(); }
    public boolean isEmpty() { return participants.isEmpty(); }
}
