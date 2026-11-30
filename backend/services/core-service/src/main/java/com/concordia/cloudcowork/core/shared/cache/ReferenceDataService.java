package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.core.document.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;

import java.util.Optional;
import java.util.List;

/** 用户/空间/成员/节点的公共查询入口。缓存原有实体，不增加 snapshot DTO。 */
public interface ReferenceDataService {
    Optional<User> findUser(long userId);
    Optional<User> findUserByEmail(String email);
    Optional<Workspace> findVisibleWorkspace(long workspaceId, long userId);
    Optional<WorkspaceMember> findMember(long workspaceId, long userId);
    Optional<DocumentNode> findDocument(long workspaceId, long nodeId);
    Optional<DocumentAccessDto> findReadableAccess(long userId, long workspaceId, long documentId);
    Optional<WsTicketDataDto> findTicketData(long userId, long documentId);
    void userChanged(long userId, String email);
    void workspaceChanged(long workspaceId);
    void memberChanged(long workspaceId, long userId);
    void documentChanged(long nodeId);
    void documentsChanged(List<Long> nodeIds);
    void documentsDeleted(List<Long> nodeIds);
}
