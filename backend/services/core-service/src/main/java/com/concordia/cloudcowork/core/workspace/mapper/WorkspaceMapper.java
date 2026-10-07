package com.concordia.cloudcowork.core.workspace.mapper;

import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Mapper
public interface WorkspaceMapper {

    @Select("SELECT permission_version FROM core.workspace WHERE id = #{workspaceId}")
    Long findPermissionVersion(@Param("workspaceId") long workspaceId);

    @Select("""
            SELECT id, name, description, slug, owner_user_id, status,
                   permission_version, created_at, updated_at, row_version
            FROM core.workspace WHERE id = #{workspaceId}
            """)
    Optional<Workspace> findById(@Param("workspaceId") long workspaceId);

    @Insert("""
            INSERT INTO core.workspace (
                name, description, slug, owner_user_id, status,
                permission_version, created_at, updated_at, row_version
            ) VALUES (
                #{name}, #{description}, #{slug}, #{ownerUserId}, #{status},
                #{permissionVersion}, #{createdAt}, #{updatedAt}, #{rowVersion}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertWorkspace(Workspace workspace);

    @Insert("""
            INSERT INTO core.workspace_member (
                workspace_id, user_id, role, status, permission_version,
                joined_at, created_at, updated_at
            ) VALUES (
                #{workspaceId}, #{userId}, #{role}, #{status}, #{permissionVersion},
                #{joinedAt}, #{createdAt}, #{updatedAt}
            )
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertMember(WorkspaceMember member);

    @Select("""
            SELECT id FROM core.workspace
            WHERE id = #{workspaceId} AND status = 'ACTIVE'
            FOR UPDATE
            """)
    Optional<Long> lockActiveWorkspace(@Param("workspaceId") long workspaceId);

    @Update("""
            UPDATE core.workspace
            SET permission_version = permission_version + 1,
                updated_at = #{now}
            WHERE id = #{workspaceId}
              AND status = 'ACTIVE'
            """)
    int bumpPermissionVersion(
            @Param("workspaceId") long workspaceId,
            @Param("now") Instant now);

    @Select("""
            SELECT w.id, w.name, w.description, w.slug, w.owner_user_id,
                   w.status, w.permission_version, w.created_at, w.updated_at,
                   w.row_version, m.role AS current_user_role
            FROM core.workspace w
            JOIN core.workspace_member m ON m.workspace_id = w.id
            JOIN core.app_user u ON u.id = m.user_id
            WHERE w.id = #{workspaceId}
              AND w.status = 'ACTIVE'
              AND m.user_id = #{userId}
              AND m.status = 'ACTIVE'
              AND u.status = 'ACTIVE'
            """)
    Optional<Workspace> findVisibleById(
            @Param("workspaceId") long workspaceId,
            @Param("userId") long userId);

    @Select("""
            SELECT w.id, w.name, w.description, w.slug, w.owner_user_id,
                   w.status, w.permission_version, w.created_at, w.updated_at,
                   w.row_version, m.role AS current_user_role
            FROM core.workspace w
            JOIN core.workspace_member m ON m.workspace_id = w.id
            JOIN core.app_user u ON u.id = m.user_id
            WHERE m.user_id = #{userId}
              AND m.status = 'ACTIVE'
              AND w.status = 'ACTIVE'
              AND u.status = 'ACTIVE'
            ORDER BY w.updated_at DESC, w.id DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<Workspace> findVisiblePage(
            @Param("userId") long userId,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Update("""
            UPDATE core.workspace w
            SET name = #{name},
                description = #{description},
                updated_at = #{updatedAt},
                row_version = row_version + 1
            WHERE w.id = #{workspaceId}
              AND w.status = 'ACTIVE'
              AND w.row_version = #{expectedVersion}
              AND EXISTS (
                  SELECT 1 FROM core.workspace_member m
                  WHERE m.workspace_id = w.id
                    AND m.user_id = #{userId}
                    AND m.status = 'ACTIVE'
                    AND m.role IN ('OWNER', 'ADMIN')
              )
            """)
    int updateWorkspace(
            @Param("workspaceId") long workspaceId,
            @Param("userId") long userId,
            @Param("name") String name,
            @Param("description") String description,
            @Param("expectedVersion") long expectedVersion,
            @Param("updatedAt") Instant updatedAt);

    @Update("""
            UPDATE core.workspace w
            SET status = 'ARCHIVED',
                permission_version = permission_version + 1,
                updated_at = #{updatedAt},
                row_version = row_version + 1
            WHERE w.id = #{workspaceId}
              AND w.status = 'ACTIVE'
              AND w.owner_user_id = #{userId}
              AND EXISTS (
                  SELECT 1 FROM core.workspace_member m
                  WHERE m.workspace_id = w.id
                    AND m.user_id = #{userId}
                    AND m.status = 'ACTIVE'
                    AND m.role = 'OWNER'
              )
            """)
    int archiveWorkspace(
            @Param("workspaceId") long workspaceId,
            @Param("userId") long userId,
            @Param("updatedAt") Instant updatedAt);
}
