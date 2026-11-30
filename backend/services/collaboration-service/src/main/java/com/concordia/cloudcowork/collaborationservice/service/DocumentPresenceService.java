package com.concordia.cloudcowork.collaborationservice.service;

import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import io.netty.channel.Channel;

public interface DocumentPresenceService {
    void register(long documentId, String generation, String connectionId, WsTicketDataDto identity, Channel channel);
    void update(long documentId, String connectionId, String anchor, String head);
    void unregister(long documentId, String connectionId);
}
