package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.core.document.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import com.concordia.cloudcowork.core.workspace.model.enums.WorkspaceMemberStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.Set;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;

@Service
public class ReferenceDataServiceImpl implements ReferenceDataService {
    private static final Set<String> READABLE_ROLES = Set.of("OWNER", "ADMIN", "EDITOR", "VIEWER");
    private final LookupCache cache;
    private final UserMapper users;
    private final WorkspaceMapper workspaces;
    private final WorkspaceMemberMapper members;
    private final DocumentMapper documents;

    public ReferenceDataServiceImpl(LookupCache cache, UserMapper users, WorkspaceMapper workspaces,
            WorkspaceMemberMapper members, DocumentMapper documents) {
        this.cache = cache;
        this.users = users;
        this.workspaces = workspaces;
        this.members = members;
        this.documents = documents;
    }

    @Override
    public Optional<User> findUser(long userId) {
        if (inWriteTransaction()) return users.findById(userId);
        return cache.get(LookupCacheKeys.user(userId), User.class, () -> users.findById(userId));
    }

    @Override
    public Optional<User> findUserByEmail(String email) {
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        return cache.get(LookupCacheKeys.userEmail(normalized), User.class, () -> users.findByEmailNormalized(normalized));
    }

    @Override
    public Optional<Workspace> findVisibleWorkspace(long workspaceId, long userId) {
        // 写事务中的授权复核（尤其 FOR UPDATE 之后）必须看数据库当前状态。
        if (inWriteTransaction()) return workspaces.findVisibleById(workspaceId, userId);
        Optional<User> user = cache.get(LookupCacheKeys.user(userId), User.class, () -> users.findById(userId));
        if (user.isEmpty() || user.get().getStatus() != UserStatus.ACTIVE) return Optional.empty();
        Optional<WorkspaceMember> member = findMember(workspaceId, userId);
        if (member.isEmpty() || member.get().getStatus() != WorkspaceMemberStatus.ACTIVE) return Optional.empty();
        Optional<Workspace> workspace = cache.get(LookupCacheKeys.workspace(workspaceId), Workspace.class,
                () -> workspaces.findById(workspaceId));
        return workspace.filter(w -> "ACTIVE".equals(w.getStatus())).map(w -> {
            // Redis 中的 Workspace 不保存用户角色；角色来自唯一一份 member 缓存。
            w.setCurrentUserRole(member.get().getRole());
            return w;
        });
    }

    @Override
    public Optional<WorkspaceMember> findMember(long workspaceId, long userId) {
        if (inWriteTransaction()) return members.findByWorkspaceAndUser(workspaceId, userId);
        return cache.get(LookupCacheKeys.member(workspaceId, userId), WorkspaceMember.class,
                () -> members.findByWorkspaceAndUser(workspaceId, userId));
    }

    @Override
    public Optional<DocumentNode> findDocument(long workspaceId, long nodeId) {
        if (inWriteTransaction()) return documents.findById(workspaceId, nodeId);
        return node(nodeId).filter(n -> Long.valueOf(workspaceId).equals(n.getWorkspaceId()));
    }

    private Optional<DocumentNode> node(long nodeId) {
        return cache.get(LookupCacheKeys.document(nodeId), DocumentNode.class, () -> documents.findByNodeId(nodeId));
    }

    @Override
    public Optional<DocumentAccessDto> findReadableAccess(long userId, long workspaceId, long documentId) {
        if (inWriteTransaction()) return documents.findReadableDocumentAccess(userId, workspaceId, documentId);
        Optional<Workspace> workspace = findVisibleWorkspace(workspaceId, userId);
        if (workspace.isEmpty() || !readable(workspace.get().getCurrentUserRole())) return Optional.empty();
        return findDocument(workspaceId, documentId).filter(n -> n.getType() == DocumentNodeType.DOCUMENT).map(n -> {
            DocumentAccessDto access = new DocumentAccessDto();
            access.setDocumentId(documentId);
            access.setWorkspaceId(workspaceId);
            access.setRole(workspace.get().getCurrentUserRole());
            access.setPermissionVersion(workspace.get().getPermissionVersion());
            return access;
        });
    }

    @Override
    public Optional<WsTicketDataDto> findTicketData(long userId, long documentId) {
        if (inWriteTransaction()) return documents.findReadableTicketData(userId, documentId);
        return node(documentId).flatMap(n -> findVisibleWorkspace(n.getWorkspaceId(), userId)
                .filter(w -> readable(w.getCurrentUserRole())).map(w -> {
                    WsTicketDataDto ticket = new WsTicketDataDto();
                    ticket.setDocumentId(documentId);
                    ticket.setWorkspaceId(w.getId());
                    ticket.setNodeType(n.getType());
                    ticket.setUserId(userId);
                    ticket.setRole(w.getCurrentUserRole());
                    ticket.setPermissionVersion(w.getPermissionVersion());
                    return ticket;
                }));
    }

    @Override public void userChanged(long userId, String email) {
        cache.refreshAfterCommit(LookupCacheKeys.user(userId), () -> users.findById(userId));
        cache.refreshAfterCommit(LookupCacheKeys.userEmail(email), () -> users.findByEmailNormalized(email));
    }
    @Override public void workspaceChanged(long workspaceId) {
        cache.refreshAfterCommit(LookupCacheKeys.workspace(workspaceId), () -> workspaces.findById(workspaceId));
    }
    @Override public void memberChanged(long workspaceId, long userId) {
        cache.refreshAfterCommit(LookupCacheKeys.member(workspaceId, userId),
                () -> members.findByWorkspaceAndUser(workspaceId, userId));
    }
    @Override public void documentChanged(long nodeId) {
        cache.refreshAfterCommit(LookupCacheKeys.document(nodeId), () -> documents.findByNodeId(nodeId));
    }
    @Override public void documentsChanged(List<Long> nodeIds) {
        Map<String, Long> idsByKey = new LinkedHashMap<>();
        nodeIds.forEach(id -> idsByKey.put(LookupCacheKeys.document(id), id));
        cache.refreshAllAfterCommit(List.copyOf(idsByKey.keySet()), present -> {
            List<Long> ids = present.stream().map(idsByKey::get).toList();
            Map<String, DocumentNode> values = new HashMap<>();
            // 大树分段查询，避免巨大的 SQL IN；没有缓存的节点根本不再查询。
            for (int from = 0; from < ids.size(); from += 500) {
                documents.findByNodeIds(ids.subList(from, Math.min(from + 500, ids.size())))
                        .forEach(node -> values.put(LookupCacheKeys.document(node.getId()), node));
            }
            return values;
        });
    }
    @Override public void documentsDeleted(List<Long> nodeIds) {
        cache.evictAllAfterCommit(nodeIds.stream().map(LookupCacheKeys::document).toList());
    }

    private static boolean readable(String role) { return role != null && READABLE_ROLES.contains(role); }
    private static boolean inWriteTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
    }
}
