package com.concordia.cloudcowork.core.identity.model.dto;

import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;

/**
 * 登录查询、业务校验和接口返回共用的数据对象。
 *
 * <p>passwordHash、status、lockedUntil 只供服务层校验，禁止序列化给前端。</p>
 */
public class LoginDto {

    private long id;
    private String email;
    private String displayName;
    private String avatarUrl;
    private Instant createdAt;
    private String accessToken;
    private String tokenType;
    private long expiresIn;
    private String sessionId;
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }

    @JsonIgnore
    private String passwordHash;

    @JsonIgnore
    private UserStatus status;

    @JsonIgnore
    private Instant lockedUntil;

    @JsonIgnore
    private String refreshToken;

    public LoginDto() {
    }

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getAvatarUrl() {
        return avatarUrl;
    }

    public void setAvatarUrl(String avatarUrl) {
        this.avatarUrl = avatarUrl;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

    public String getTokenType() {
        return tokenType;
    }

    public void setTokenType(String tokenType) {
        this.tokenType = tokenType;
    }

    public long getExpiresIn() {
        return expiresIn;
    }

    public void setExpiresIn(long expiresIn) {
        this.expiresIn = expiresIn;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public UserStatus getStatus() {
        return status;
    }

    public void setStatus(UserStatus status) {
        this.status = status;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public void setLockedUntil(Instant lockedUntil) {
        this.lockedUntil = lockedUntil;
    }

    public String getRefreshToken() {
        return refreshToken;
    }

    public void setRefreshToken(String refreshToken) {
        this.refreshToken = refreshToken;
    }
}
