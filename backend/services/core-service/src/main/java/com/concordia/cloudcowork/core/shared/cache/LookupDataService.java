package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import java.util.Optional;

public interface LookupDataService {
    Optional<User> user(long id);
    Optional<User> userEmail(String email);
    Optional<Workspace> workspace(long id);
    Optional<WorkspaceMember> member(long workspaceId, long userId);
    Optional<DocumentNode> document(long id);
}
