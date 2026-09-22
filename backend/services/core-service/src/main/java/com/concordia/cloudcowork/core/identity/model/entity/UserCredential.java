package com.concordia.cloudcowork.core.identity.model.entity;

import java.time.Instant;

/**
 * 对应数据库表 core.user_credential。
 * 密码字段保存 PasswordEncoder 生成的哈希值，绝不能保存明文密码。
 */
public class UserCredential {

    private Long userId;
    private String passwordHash;
    private Instant passwordChangedAt;
    private Integer failedAttempts;
    private Instant lockedUntil;
    private Instant updatedAt;

    public UserCredential() {
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public Instant getPasswordChangedAt() {
        return passwordChangedAt;
    }

    public void setPasswordChangedAt(Instant passwordChangedAt) {
        this.passwordChangedAt = passwordChangedAt;
    }

    public Integer getFailedAttempts() {
        return failedAttempts;
    }

    public void setFailedAttempts(Integer failedAttempts) {
        this.failedAttempts = failedAttempts;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public void setLockedUntil(Instant lockedUntil) {
        this.lockedUntil = lockedUntil;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
