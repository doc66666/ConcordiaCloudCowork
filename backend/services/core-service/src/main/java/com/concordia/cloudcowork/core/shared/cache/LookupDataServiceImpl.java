package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import org.springframework.stereotype.Service;
import java.util.Locale;
import java.util.Optional;
import static com.concordia.cloudcowork.core.shared.cache.CachedLookup.Kind.*;

/** 独立 Bean 保证组合查询也是跨代理调用，避免 this 调用绕过 Spring AOP。 */
@Service
public class LookupDataServiceImpl implements LookupDataService {
    private final UserMapper users;
    private final WorkspaceMapper workspaces;
    private final WorkspaceMemberMapper members;
    private final DocumentMapper documents;
    public LookupDataServiceImpl(UserMapper users, WorkspaceMapper workspaces, WorkspaceMemberMapper members, DocumentMapper documents) {
        this.users=users; this.workspaces=workspaces; this.members=members; this.documents=documents;
    }
    @CachedLookup(value=USER, type=User.class)
    public Optional<User> user(long id) { return users.findById(id); }
    @CachedLookup(value=USER_EMAIL, type=User.class)
    public Optional<User> userEmail(String email) { return users.findByEmailNormalized(email.strip().toLowerCase(Locale.ROOT)); }
    @CachedLookup(value=WORKSPACE, type=Workspace.class)
    public Optional<Workspace> workspace(long id) { return workspaces.findById(id); }
    @CachedLookup(value=MEMBER, type=WorkspaceMember.class)
    public Optional<WorkspaceMember> member(long workspaceId, long userId) { return members.findByWorkspaceAndUser(workspaceId,userId); }
    @CachedLookup(value=DOCUMENT, type=DocumentNode.class)
    public Optional<DocumentNode> document(long id) { return documents.findByNodeId(id); }
}
