package com.concordia.cloudcowork.collaborationservice.service.impl;

import com.concordia.cloudcowork.collaborationservice.model.dto.JoinDocumentDto;
import com.concordia.cloudcowork.collaborationservice.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.collaborationservice.service.DocumentSessionService;
import com.concordia.cloudcowork.collaborationservice.client.CoreDocumentAccessClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSession;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import io.netty.channel.Channel;
import org.springframework.stereotype.Service;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;

@Service
public class DocumentSessionServiceImpl implements DocumentSessionService {
    private final CoreDocumentAccessClient accessClient;
    private final ConcurrentHashMap<Long, DocumentSession> sessions = new ConcurrentHashMap<>();

    public DocumentSessionServiceImpl(CoreDocumentAccessClient accessClient) { this.accessClient = accessClient; }

    @Override
    public long validateJoinBinding(WsTicketDataDto identity, JoinDocumentDto request) {
        if (identity == null || identity.getDocumentId() == null || identity.getDocumentId() <= 0
                || identity.getUserId() == null || identity.getUserId() <= 0
                || identity.getWorkspaceId() == null || identity.getWorkspaceId() <= 0) {
            throw new RealtimeRequestException(RealtimeErrorCode.AUTH_REQUIRED, "Authenticated connection is required");
        }
        if (request == null) throw malformed();
        long documentId = decimal(request.getDocumentId(), false);
        if (documentId != identity.getDocumentId()) {
            throw new RealtimeRequestException(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE, "Document is not accessible");
        }
        String clientId = request.getClientInstanceId();
        if (clientId == null || !clientId.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                || !clientId.equalsIgnoreCase(identity.getClientInstanceId())) throw malformed();
        decimal(request.getLastSeenServerSeq(), true);
        if (!Integer.valueOf(1).equals(request.getSchemaVersion())) throw malformed();
        return documentId;
    }

    @Override
    public DocumentAccessDto authorizeJoin(WsTicketDataDto identity, JoinDocumentDto request) {
        long documentId = validateJoinBinding(identity, request);
        return accessClient.check(identity.getUserId(), identity.getWorkspaceId(), documentId, identity.getSessionId());
    }

    @Override
    public DocumentAccessDto revalidateAccess(WsTicketDataDto identity) {
        return accessClient.check(identity.getUserId(), identity.getWorkspaceId(), identity.getDocumentId(), identity.getSessionId());
    }

    @Override
    public void join(long documentId, Channel channel) {
        requireEventLoop(channel);
        if (!channel.isActive()) return;
        // 新建会话和加入连接原子完成，避免最后一人退出与新成员加入交错产生孤儿会话。
        // compute 里没有 RPC/数据库/网络等待；这里只修改本机内存。
        sessions.compute(documentId, (id, session) -> {
            if (session == null) session = new DocumentSession(id);
            session.add(channel);
            return session;
        });
    }

    @Override
    public void leave(long documentId, Channel channel) {
        requireEventLoop(channel);
        sessions.computeIfPresent(documentId, (id, session) -> {
            session.remove(channel);
            return session.isEmpty() ? null : session;
        });
    }

    @Override
    public int participantCount(long documentId) {
        var session = sessions.get(documentId);
        return session == null ? 0 : session.participantCount();
    }

    @Override
    public List<Channel> findParticipants(long documentId) {
        var session = sessions.get(documentId);
        return session == null ? List.of() : session.participantsSnapshot();
    }

    private static void requireEventLoop(Channel channel) {
        if (!channel.eventLoop().inEventLoop()) throw new IllegalStateException("Connection state requires its EventLoop");
    }

    private static long decimal(String value, boolean allowZero) {
        if (value == null || value.length() > 19 || !value.matches(allowZero ? "0|[1-9][0-9]*" : "[1-9][0-9]*"))
            throw malformed();
        try { return Long.parseLong(value); }
        catch (NumberFormatException e) { throw malformed(); }
    }

    private static RealtimeRequestException malformed() {
        return new RealtimeRequestException(RealtimeErrorCode.MALFORMED_CONTROL_FRAME, "Invalid JOIN parameters");
    }
}
