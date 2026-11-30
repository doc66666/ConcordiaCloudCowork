package com.concordia.cloudcowork.core.identity.mapper;

import com.concordia.cloudcowork.core.identity.model.entity.RefreshSession;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.ObjectTypeHandler;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface RefreshSessionMapper {
    // Locate without locking a token first: all writers lock the stable family before its tokens.
    @Select("SELECT * FROM core.refresh_session WHERE token_hash = #{tokenHash}")
    @org.apache.ibatis.annotations.ResultMap("refreshSessionResult")
    Optional<RefreshSession> findByTokenHash(@Param("tokenHash") byte[] tokenHash);

    @Insert("""
            INSERT INTO core.refresh_session (
                id,
                family_id,
                user_id,
                token_hash,
                device_id,
                parent_id,
                replaced_by_id,
                issued_at,
                expires_at,
                consumed_at,
                revoked_at,
                revoke_reason
            )
            VALUES (
                #{id,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{familyId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{userId},
                #{tokenHash},
                #{deviceId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{parentId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{replacedById,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{issuedAt},
                #{expiresAt},
                #{consumedAt},
                #{revokedAt},
                #{revokeReason}
            )
            """)
    int insert(RefreshSession refreshSession);

    @Select("""
            SELECT
                id,
                family_id,
                user_id,
                token_hash,
                device_id,
                parent_id,
                replaced_by_id,
                issued_at,
                expires_at,
                consumed_at,
                revoked_at,
                revoke_reason
            FROM core.refresh_session
            WHERE token_hash = #{tokenHash}
            FOR UPDATE
            """)
    @Results(id = "refreshSessionResult", value = {
            @Result(property = "id", column = "id", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class),
            @Result(property = "familyId", column = "family_id", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "tokenHash", column = "token_hash"),
            @Result(property = "deviceId", column = "device_id", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class),
            @Result(property = "parentId", column = "parent_id", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class),
            @Result(property = "replacedById", column = "replaced_by_id", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class),
            @Result(property = "issuedAt", column = "issued_at"),
            @Result(property = "expiresAt", column = "expires_at"),
            @Result(property = "consumedAt", column = "consumed_at"),
            @Result(property = "revokedAt", column = "revoked_at"),
            @Result(property = "revokeReason", column = "revoke_reason")
    })
    Optional<RefreshSession> findByTokenHashForUpdate(
            @Param("tokenHash") byte[] tokenHash);

    @Update("""
            UPDATE core.refresh_session
            SET
                consumed_at = #{consumedAt},
                replaced_by_id = #{replacedById,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
            WHERE id = #{id,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND consumed_at IS NULL
              AND revoked_at IS NULL
            """)
    int markRotated(
            @Param("id") UUID id,
            @Param("replacedById") UUID replacedById,
            @Param("consumedAt") Instant consumedAt);

    @Update("""
            UPDATE core.refresh_session
            SET
                revoked_at = #{revokedAt},
                revoke_reason = #{revokeReason}
            WHERE family_id = #{familyId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND revoked_at IS NULL
            """)
    int revokeFamily(
            @Param("familyId") UUID familyId,
            @Param("revokedAt") Instant revokedAt,
            @Param("revokeReason") String revokeReason);
}
