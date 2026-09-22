package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.exception.InvalidRefreshTokenException;
import com.concordia.cloudcowork.core.identity.exception.RefreshTokenReuseException;
import com.concordia.cloudcowork.core.identity.mapper.RefreshSessionMapper;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.entity.RefreshSession;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

@Service
public class RefreshSessionService {

    private static final int TOKEN_BYTE_LENGTH = 32;

    private final RefreshSessionMapper refreshSessionMapper;
    private final UserMapper userMapper;
    private final JwtService jwtService;
    private final Clock clock;
    private final long refreshTokenTtlSeconds;
    private final SecureRandom secureRandom = new SecureRandom();

    public RefreshSessionService(
            RefreshSessionMapper refreshSessionMapper,
            UserMapper userMapper,
            JwtService jwtService,
            Clock clock,
            @Value("${app.auth.refresh-token-ttl-seconds}")
            long refreshTokenTtlSeconds) {
        if (refreshTokenTtlSeconds <= 0) {
            throw new IllegalArgumentException("Refresh-token TTL must be positive");
        }
        this.refreshSessionMapper = refreshSessionMapper;
        this.userMapper = userMapper;
        this.jwtService = jwtService;
        this.clock = clock;
        this.refreshTokenTtlSeconds = refreshTokenTtlSeconds;
    }

    public String createInitialSession(long userId) {
        Instant issuedAt = clock.instant();

        RefreshSession refreshSession = new RefreshSession();
        refreshSession.setId(UUID.randomUUID());
        refreshSession.setFamilyId(UUID.randomUUID());
        refreshSession.setUserId(userId);
        refreshSession.setDeviceId(UUID.randomUUID());
        refreshSession.setIssuedAt(issuedAt);
        refreshSession.setExpiresAt(issuedAt.plusSeconds(refreshTokenTtlSeconds));

        return insertSessionAndReturnToken(refreshSession);
    }

    @Transactional(noRollbackFor = {
            InvalidRefreshTokenException.class,
            RefreshTokenReuseException.class
    })
    public LoginDto rotate(String currentRefreshToken) {
        if (currentRefreshToken == null || currentRefreshToken.isBlank()) {
            throw new InvalidRefreshTokenException();
        }

        RefreshSession currentSession = refreshSessionMapper
                .findByTokenHashForUpdate(sha256(currentRefreshToken))
                .orElseThrow(InvalidRefreshTokenException::new);

        Instant now = clock.instant();

        if (currentSession.getConsumedAt() != null) {
            refreshSessionMapper.revokeFamily(
                    currentSession.getFamilyId(),
                    now,
                    "REUSE");
            throw new RefreshTokenReuseException();
        }

        if (currentSession.getRevokedAt() != null
                || !now.isBefore(currentSession.getExpiresAt())) {
            throw new InvalidRefreshTokenException();
        }

        LoginDto loginDto = userMapper.findLoginUserById(currentSession.getUserId())
                .orElseThrow(InvalidRefreshTokenException::new);
        if (loginDto.getStatus() != UserStatus.ACTIVE) {
            refreshSessionMapper.revokeFamily(
                    currentSession.getFamilyId(),
                    now,
                    "USER_DISABLED");
            throw new InvalidRefreshTokenException();
        }

        RefreshSession replacementSession = new RefreshSession();
        replacementSession.setId(UUID.randomUUID());
        replacementSession.setFamilyId(currentSession.getFamilyId());
        replacementSession.setUserId(currentSession.getUserId());
        replacementSession.setDeviceId(currentSession.getDeviceId());
        replacementSession.setParentId(currentSession.getId());
        replacementSession.setIssuedAt(now);
        replacementSession.setExpiresAt(now.plusSeconds(refreshTokenTtlSeconds));

        String replacementToken = insertSessionAndReturnToken(replacementSession);

        int rotatedSessions = refreshSessionMapper.markRotated(
                currentSession.getId(),
                replacementSession.getId(),
                now);
        if (rotatedSessions != 1) {
            throw new IllegalStateException(
                    "Expected to rotate one refresh session, but updated "
                            + rotatedSessions);
        }

        jwtService.issueAccessToken(loginDto);
        loginDto.setRefreshToken(replacementToken);
        return loginDto;
    }

    @Transactional
    public boolean logout(String currentRefreshToken) {
        if (currentRefreshToken == null || currentRefreshToken.isBlank()) {
            return true;
        }

        refreshSessionMapper
                .findByTokenHashForUpdate(sha256(currentRefreshToken))
                .ifPresent(refreshSession -> refreshSessionMapper.revokeFamily(
                        refreshSession.getFamilyId(),
                        clock.instant(),
                        "LOGOUT"));
        return true;
    }

    private String insertSessionAndReturnToken(RefreshSession refreshSession) {
        byte[] randomBytes = new byte[TOKEN_BYTE_LENGTH];
        secureRandom.nextBytes(randomBytes);
        String refreshToken = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(randomBytes);
        refreshSession.setTokenHash(sha256(refreshToken));

        int insertedSessions = refreshSessionMapper.insert(refreshSession);
        if (insertedSessions != 1) {
            throw new IllegalStateException(
                    "Expected to insert one refresh session, but inserted "
                            + insertedSessions);
        }

        return refreshToken;
    }

    private byte[] sha256(String value) {
        try {
            MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
            return messageDigest.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }
}
