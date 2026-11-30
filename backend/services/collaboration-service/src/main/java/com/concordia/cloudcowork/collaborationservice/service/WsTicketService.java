package com.concordia.cloudcowork.collaborationservice.service;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
public interface WsTicketService {
    WsTicketDataDto consume(String ticket);
}
