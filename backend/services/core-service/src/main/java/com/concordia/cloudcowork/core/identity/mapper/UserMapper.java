package com.concordia.cloudcowork.core.identity.mapper;

import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.Optional;

@Mapper
public interface UserMapper {

    @Select("""
            SELECT id, email, email_normalized, display_name, avatar_url, status,
                   created_at, updated_at, row_version
            FROM core.app_user WHERE id = #{userId}
            """)
    Optional<User> findById(@Param("userId") long userId);

    @Select("""
            SELECT id, email, email_normalized, status
            FROM core.app_user
            WHERE email_normalized = #{emailNormalized}
            """)
    Optional<User> findByEmailNormalized(String emailNormalized);

    @Select("""
            SELECT
                u.id,
                u.email,
                u.display_name,
                u.avatar_url,
                u.status,
                u.created_at,
                c.password_hash,
                c.locked_until
            FROM core.app_user u
            JOIN core.user_credential c ON c.user_id = u.id
            WHERE u.email_normalized = #{emailNormalized}
            """)
    Optional<LoginDto> findLoginCredentialByEmailNormalized(
            String emailNormalized);

    @Select("""
            SELECT
                id,
                email,
                display_name,
                avatar_url,
                status,
                created_at
            FROM core.app_user
            WHERE id = #{userId}
            """)
    Optional<LoginDto> findLoginUserById(long userId);

    @Update("""
            UPDATE core.user_credential
            SET
                failed_attempts = CASE
                    WHEN locked_until IS NOT NULL AND locked_until <= #{now}
                        THEN 1
                    ELSE failed_attempts + 1
                END,
                locked_until = CASE
                    WHEN locked_until IS NOT NULL AND locked_until <= #{now}
                        THEN NULL
                    WHEN failed_attempts + 1 >= #{maxFailedAttempts}
                        THEN #{newLockedUntil}
                    ELSE locked_until
                END,
                updated_at = #{now}
            WHERE user_id = #{userId}
              AND (locked_until IS NULL OR locked_until <= #{now})
            """)
    int recordLoginFailure(
            @Param("userId") long userId,
            @Param("maxFailedAttempts") int maxFailedAttempts,
            @Param("now") Instant now,
            @Param("newLockedUntil") Instant newLockedUntil);

    @Update("""
            UPDATE core.user_credential
            SET
                failed_attempts = 0,
                locked_until = NULL,
                updated_at = #{now}
            WHERE user_id = #{userId}
            """)
    int clearLoginFailures(
            @Param("userId") long userId,
            @Param("now") Instant now);
}
