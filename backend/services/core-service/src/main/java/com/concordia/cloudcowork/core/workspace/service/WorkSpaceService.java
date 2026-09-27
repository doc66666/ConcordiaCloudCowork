package com.concordia.cloudcowork.core.workspace.service;

import com.concordia.cloudcowork.core.workspace.model.dto.CreateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.dto.UpdateWorkspaceRequestDto;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;

import java.util.List;

public interface WorkSpaceService {
    Workspace createWorkspace(Long userId, CreateWorkspaceRequestDto createWorkspaceRequestDto);

    List<Workspace> listWorkspaces(Long userId, int limit, int offset);

    Workspace getWorkspace(Long userId, Long workspaceId);

    /** 校验当前用户能否在空间内编辑内容；只校验，不负责加锁。 */
    Workspace requireEditableWorkspace(Long userId, Long workspaceId);

    Workspace updateWorkspace(
            Long userId, Long workspaceId, UpdateWorkspaceRequestDto updateRequestDto);

    boolean archiveWorkspace(Long userId, Long workspaceId);
}
