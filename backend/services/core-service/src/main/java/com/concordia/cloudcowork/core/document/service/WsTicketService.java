package com.concordia.cloudcowork.core.document.service;

import com.concordia.cloudcowork.core.document.model.dto.CreateWsTicketDto;
import com.concordia.cloudcowork.core.document.model.vo.WsTicketVo;

public interface WsTicketService {
    WsTicketVo issueTicket(Long userId, Long documentId, CreateWsTicketDto request, String sessionId);
}
