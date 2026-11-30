package com.concordia.cloudcowork.core.workspace.mapper;

import com.concordia.cloudcowork.core.workspace.model.entity.WorkspaceInvitation;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface WorkspaceInvitationMapper {
    @Update("""
            UPDATE core.workspace_invitation SET status = 'DECLINED', updated_at = #{now}
            WHERE id = #{invitationId,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND invitee_user_id = #{userId} AND status = 'PENDING' AND expires_at > #{now}
            """)
    int declinePending(@Param("invitationId") UUID invitationId,
            @Param("userId") long userId, @Param("now") Instant now);

    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM core.workspace_member m
                WHERE m.workspace_id = #{workspaceId}
                  AND m.user_id = #{inviteeUserId}
                  AND m.status IN ('ACTIVE', 'SUSPENDED')
            )
            """)
    boolean hasBlockingMembershipForUser(
            @Param("workspaceId") long workspaceId,
            @Param("inviteeUserId") long inviteeUserId);

    @Update("""
            UPDATE core.workspace_invitation
            SET status = 'EXPIRED', updated_at = #{now}
            WHERE workspace_id = #{workspaceId}
              AND invitee_user_id = #{inviteeUserId}
              AND status = 'PENDING'
              AND expires_at <= #{now}
            """)
    int expirePendingForInvitee(
            @Param("workspaceId") long workspaceId,
            @Param("inviteeUserId") long inviteeUserId,
            @Param("now") Instant now);

    @Insert("""
            INSERT INTO core.workspace_invitation (
                id, workspace_id, invitee_user_id, role, status,
                invited_by, expires_at, created_at, updated_at
            )
            SELECT
                #{id,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{workspaceId}, #{inviteeUserId}, #{role}, #{status},
                #{invitedBy}, #{expiresAt}, #{createdAt}, #{updatedAt}
            WHERE EXISTS (
                SELECT 1 FROM core.workspace w
                JOIN core.workspace_member m ON m.workspace_id = w.id
                WHERE w.id = #{workspaceId}
                  AND w.status = 'ACTIVE'
                  AND m.user_id = #{invitedBy}
                  AND m.status = 'ACTIVE'
                  AND m.role IN ('OWNER', 'ADMIN')
                  AND (m.role = 'OWNER' OR #{role} IN ('EDITOR', 'VIEWER'))
            )
              AND EXISTS (
                SELECT 1 FROM core.app_user u
                WHERE u.id = #{inviteeUserId}
                  AND u.status = 'ACTIVE'
            )
              AND NOT EXISTS (
                SELECT 1 FROM core.workspace_member m
                WHERE m.workspace_id = #{workspaceId}
                  AND m.user_id = #{inviteeUserId}
                  AND m.status IN ('ACTIVE', 'SUSPENDED')
            )
            ON CONFLICT (workspace_id, invitee_user_id)
                WHERE status = 'PENDING' DO NOTHING
            """)
    int insertInvitation(WorkspaceInvitation invitation);

    @Select("""
            SELECT id, workspace_id, invitee_user_id, role, status,
                   invited_by, expires_at, accepted_at, created_at, updated_at
            FROM core.workspace_invitation
            WHERE workspace_id = #{workspaceId}
              AND id = #{invitationId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
            """)
    Optional<WorkspaceInvitation> findById(
            @Param("workspaceId") long workspaceId,
            @Param("invitationId") UUID invitationId);

    @Select("""
            SELECT id, workspace_id, invitee_user_id, role, status,
                   invited_by, expires_at, accepted_at, created_at, updated_at
            FROM core.workspace_invitation
            WHERE id = #{invitationId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
            """)
    Optional<WorkspaceInvitation> findByInvitationId(@Param("invitationId") UUID invitationId);

    @Select("""
            SELECT EXISTS (
                SELECT 1
                FROM core.workspace_member m
                JOIN core.workspace w ON w.id = m.workspace_id
                JOIN core.app_user u ON u.id = m.user_id
                WHERE m.workspace_id = #{workspaceId}
                  AND m.user_id = #{userId}
                  AND m.status = 'ACTIVE'
                  AND w.status = 'ACTIVE'
                  AND u.status = 'ACTIVE'
            )
            """)
    boolean hasActiveMembershipForUser(
            @Param("workspaceId") long workspaceId,
            @Param("userId") long userId);

    @Update("""
            UPDATE core.workspace_invitation i
            SET status = 'REVOKED', updated_at = #{now}
            WHERE i.workspace_id = #{workspaceId}
              AND i.id = #{invitationId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND i.status = 'PENDING'
              AND i.expires_at > #{now}
              AND EXISTS (
                  SELECT 1 FROM core.workspace w
                  JOIN core.workspace_member m ON m.workspace_id = w.id
                  WHERE w.id = i.workspace_id
                    AND w.status = 'ACTIVE'
                    AND m.user_id = #{userId}
                    AND m.status = 'ACTIVE'
                    AND m.role IN ('OWNER', 'ADMIN')
              )
            """)
    int revokePending(
            @Param("workspaceId") long workspaceId,
            @Param("invitationId") UUID invitationId,
            @Param("userId") long userId,
            @Param("now") Instant now);

    @Update("""
            UPDATE core.workspace_invitation i
            SET status = 'ACCEPTED', accepted_at = #{now}, updated_at = #{now}
            WHERE i.id = #{invitationId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND i.invitee_user_id = #{userId}
              AND i.status = 'PENDING'
              AND i.expires_at > #{now}
              AND EXISTS (
                  SELECT 1 FROM core.workspace w
                  WHERE w.id = i.workspace_id AND w.status = 'ACTIVE'
              )
              AND EXISTS (
                  SELECT 1 FROM core.app_user u
                  WHERE u.id = i.invitee_user_id AND u.status = 'ACTIVE'
              )
              AND NOT EXISTS (
                  SELECT 1 FROM core.workspace_member m
                  WHERE m.workspace_id = i.workspace_id
                    AND m.user_id = #{userId}
                    AND m.status IN ('ACTIVE', 'SUSPENDED')
              )
            """)
    int acceptPending(
            @Param("invitationId") UUID invitationId,
            @Param("userId") long userId,
            @Param("now") Instant now);
}
