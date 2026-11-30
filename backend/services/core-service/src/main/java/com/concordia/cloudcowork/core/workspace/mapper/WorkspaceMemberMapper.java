package com.concordia.cloudcowork.core.workspace.mapper;

import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceMember;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Mapper
public interface WorkspaceMemberMapper {

    @Select("""
            SELECT id, workspace_id, user_id, role, status, permission_version,
                   joined_at, created_at, updated_at
            FROM core.workspace_member
            WHERE workspace_id = #{workspaceId}
              AND status IN ('ACTIVE', 'SUSPENDED')
            ORDER BY id
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<WorkspaceMember> findPage(
            @Param("workspaceId") long workspaceId,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Select("""
            SELECT id, workspace_id, user_id, role, status, permission_version,
                   joined_at, created_at, updated_at
            FROM core.workspace_member
            WHERE workspace_id = #{workspaceId}
              AND user_id = #{userId}
            """)
    Optional<WorkspaceMember> findByWorkspaceAndUser(
            @Param("workspaceId") long workspaceId,
            @Param("userId") long userId);

    @Update("""
            UPDATE core.workspace_member m
            SET role = #{newRole},
                permission_version = permission_version + 1,
                updated_at = #{now}
            WHERE m.workspace_id = #{workspaceId}
              AND m.user_id = #{targetUserId}
              AND m.status IN ('ACTIVE', 'SUSPENDED')
              AND m.role = #{expectedRole}
              AND m.role <> 'OWNER'
              AND EXISTS (
                  SELECT 1 FROM core.workspace w
                  JOIN core.workspace_member actor ON actor.workspace_id = w.id
                  WHERE w.id = m.workspace_id
                    AND w.status = 'ACTIVE'
                    AND w.owner_user_id <> m.user_id
                    AND actor.user_id = #{actorUserId}
                    AND actor.status = 'ACTIVE'
                    AND (actor.role = 'OWNER'
                         OR (actor.role = 'ADMIN'
                             AND m.role IN ('EDITOR', 'VIEWER')
                             AND #{newRole} IN ('EDITOR', 'VIEWER')))
              )
            """)
    int updateRole(
            @Param("workspaceId") long workspaceId,
            @Param("actorUserId") long actorUserId,
            @Param("targetUserId") long targetUserId,
            @Param("expectedRole") String expectedRole,
            @Param("newRole") String newRole,
            @Param("now") Instant now);

    @Update("""
            UPDATE core.workspace_member m
            SET status = 'LEFT',
                permission_version = permission_version + 1,
                updated_at = #{now}
            WHERE m.workspace_id = #{workspaceId}
              AND m.user_id = #{targetUserId}
              AND m.status IN ('ACTIVE', 'SUSPENDED')
              AND m.role = #{expectedRole}
              AND m.role <> 'OWNER'
              AND EXISTS (
                  SELECT 1 FROM core.workspace w
                  JOIN core.workspace_member actor ON actor.workspace_id = w.id
                  WHERE w.id = m.workspace_id
                    AND w.status = 'ACTIVE'
                    AND w.owner_user_id <> m.user_id
                    AND actor.user_id = #{actorUserId}
                    AND actor.status = 'ACTIVE'
                    AND (actor.role = 'OWNER'
                         OR (actor.role = 'ADMIN'
                             AND m.role IN ('EDITOR', 'VIEWER')))
              )
            """)
    int markLeft(
            @Param("workspaceId") long workspaceId,
            @Param("actorUserId") long actorUserId,
            @Param("targetUserId") long targetUserId,
            @Param("expectedRole") String expectedRole,
            @Param("now") Instant now);

    @Update("""
            UPDATE core.workspace_member m
            SET role = #{role},
                status = 'ACTIVE',
                permission_version = permission_version + 1,
                joined_at = #{now},
                updated_at = #{now}
            WHERE m.workspace_id = #{workspaceId}
              AND m.user_id = #{userId}
              AND m.status = 'LEFT'
              AND EXISTS (
                  SELECT 1 FROM core.workspace w
                  WHERE w.id = m.workspace_id AND w.status = 'ACTIVE'
              )
              AND EXISTS (
                  SELECT 1 FROM core.app_user u
                  WHERE u.id = m.user_id AND u.status = 'ACTIVE'
              )
            """)
    int reactivateLeftMember(
            @Param("workspaceId") long workspaceId,
            @Param("userId") long userId,
            @Param("role") String role,
            @Param("now") Instant now);
}
