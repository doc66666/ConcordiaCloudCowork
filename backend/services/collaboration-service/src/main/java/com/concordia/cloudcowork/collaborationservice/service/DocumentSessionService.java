package com.concordia.cloudcowork.collaborationservice.service;

import com.concordia.cloudcowork.collaborationservice.model.dto.JoinDocumentDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import io.netty.channel.Channel;
import java.util.List;

public interface DocumentSessionService {
    /** 检查参数和票据绑定；不把票据 role 当作当前权限。 */
    long validateJoinBinding(WsTicketDataDto identity, JoinDocumentDto request);

    /** 阻塞内部 HTTP 验权，必须在业务线程池执行；此方法不注册连接。 */
    DocumentAccessDto authorizeJoin(WsTicketDataDto identity, JoinDocumentDto request);

    /** 已 JOIN 连接的低频权限复核，同样只能在业务线程池执行。 */
    DocumentAccessDto revalidateAccess(WsTicketDataDto identity);

    /** 以下连接状态操作必须回到该 Channel 的 EventLoop，与断线清理串行执行。 */
    void join(long documentId, Channel channel);
    void leave(long documentId, Channel channel);
    int participantCount(long documentId);

    /** 只查本机内存，返回该文档当前连接的集合快照，不暴露内部可变 Map。 */
    List<Channel> findParticipants(long documentId);
}
