package com.concordia.cloudcowork.core.identity.mapper;

import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.entity.UserCredential;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;

@Mapper
public interface RegisterMapper {
    @Insert("""
        INSERT INTO core.app_user (
            email,
            email_normalized,
            display_name,
            avatar_url,
            status,
            created_at,
            updated_at,
            row_version
        )
        VALUES (
            #{email},
            #{emailNormalized},
            #{displayName},
            #{avatarUrl},
            #{status},
            #{createdAt},
            #{updatedAt},
            #{rowVersion}
        )
        """)
    @Options(
            useGeneratedKeys = true,
            keyProperty = "id",
            keyColumn = "id"
    )
    int registerUser(User user);

    @Insert("""
        INSERT INTO core.user_credential (
            user_id,
            password_hash,
            password_changed_at,
            failed_attempts,
            locked_until,
            updated_at
        )
        VALUES (
            #{userId},
            #{passwordHash},
            #{passwordChangedAt},
            #{failedAttempts},
            #{lockedUntil},
            #{updatedAt}
        )
        """)
    int registerUserCredential(UserCredential userCredential);
}
