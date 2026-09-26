package com.concordia.cloudcowork.core.workspace.service;

import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;

import java.util.List;

public interface WorkspaceMemberService {
    List<WorkspaceMember> listMembers(Long actorUserId, Long workspaceId, int limit, int offset);

    WorkspaceMember getMember(Long actorUserId, Long workspaceId, Long targetUserId);

    WorkspaceMember updateRole(Long actorUserId, Long workspaceId, Long targetUserId, String newRole);

    boolean removeMember(Long actorUserId, Long workspaceId, Long targetUserId);
}
