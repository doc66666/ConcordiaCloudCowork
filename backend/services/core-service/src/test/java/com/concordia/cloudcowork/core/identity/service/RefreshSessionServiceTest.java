package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.exception.RefreshTokenReuseException;
import com.concordia.cloudcowork.core.identity.mapper.RefreshSessionMapper;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.entity.RefreshSession;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RefreshSessionServiceTest {

    private static final Instant NOW = Instant.parse("2026-09-22T12:00:00Z");
    private static final long THIRTY_DAYS_IN_SECONDS = 2_592_000;

    @Test
    void storesOnlyHashAndReturnsThirtyTwoByteRandomToken() throws Exception {
        RefreshSessionMapper refreshSessionMapper = mock(RefreshSessionMapper.class);
        when(refreshSessionMapper.findByTokenHash(any())).thenAnswer(call -> refreshSessionMapper.findByTokenHashForUpdate(call.getArgument(0)));
        UserMapper userMapper = mock(UserMapper.class);
        JwtService jwtService = mock(JwtService.class);
        when(refreshSessionMapper.insert(any(RefreshSession.class))).thenReturn(1);

        RefreshSessionService refreshSessionService = new RefreshSessionService(
                refreshSessionMapper,
                userMapper,
                jwtService, families(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                THIRTY_DAYS_IN_SECONDS);

        String refreshToken = refreshSessionService.createInitialSession(login());

        ArgumentCaptor<RefreshSession> sessionCaptor =
                ArgumentCaptor.forClass(RefreshSession.class);
        verify(refreshSessionMapper).insert(sessionCaptor.capture());
        RefreshSession storedSession = sessionCaptor.getValue();

        assertThat(Base64.getUrlDecoder().decode(refreshToken)).hasSize(32);
        assertThat(storedSession.getTokenHash()).containsExactly(
                MessageDigest.getInstance("SHA-256")
                        .digest(refreshToken.getBytes(StandardCharsets.UTF_8)));
        assertThat(storedSession.getTokenHash())
                .isNotEqualTo(refreshToken.getBytes(StandardCharsets.UTF_8));
        assertThat(storedSession.getUserId()).isEqualTo(1001);
        assertThat(storedSession.getId()).isNotNull();
        assertThat(storedSession.getFamilyId()).isNotNull();
        assertThat(storedSession.getDeviceId()).isNotNull();
        assertThat(storedSession.getIssuedAt()).isEqualTo(NOW);
        assertThat(storedSession.getExpiresAt())
                .isEqualTo(NOW.plusSeconds(THIRTY_DAYS_IN_SECONDS));
        assertThat(storedSession.getParentId()).isNull();
        assertThat(storedSession.getReplacedById()).isNull();
        assertThat(storedSession.getConsumedAt()).isNull();
        assertThat(storedSession.getRevokedAt()).isNull();
    }

    @Test
    void rotatesActiveTokenAndLinksReplacementToParent() throws Exception {
        RefreshSessionMapper refreshSessionMapper = mock(RefreshSessionMapper.class);
        when(refreshSessionMapper.findByTokenHash(any())).thenAnswer(call -> refreshSessionMapper.findByTokenHashForUpdate(call.getArgument(0)));
        UserMapper userMapper = mock(UserMapper.class);
        JwtService jwtService = mock(JwtService.class);
        String currentToken = "current-refresh-token";

        RefreshSession currentSession = activeSession(currentToken);
        LoginDto loginDto = new LoginDto();
        loginDto.setId(1001);
        loginDto.setStatus(UserStatus.ACTIVE);

        when(refreshSessionMapper.findByTokenHashForUpdate(sha256(currentToken)))
                .thenReturn(Optional.of(currentSession));
        when(userMapper.findLoginUserById(1001)).thenReturn(Optional.of(loginDto));
        when(refreshSessionMapper.insert(any(RefreshSession.class))).thenReturn(1);
        when(refreshSessionMapper.markRotated(
                org.mockito.ArgumentMatchers.eq(currentSession.getId()),
                org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.eq(NOW)))
                .thenReturn(1);

        RefreshSessionService refreshSessionService = new RefreshSessionService(
                refreshSessionMapper,
                userMapper,
                jwtService, families(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                THIRTY_DAYS_IN_SECONDS);

        LoginDto result = refreshSessionService.rotate(currentToken, null);

        ArgumentCaptor<RefreshSession> sessionCaptor =
                ArgumentCaptor.forClass(RefreshSession.class);
        verify(refreshSessionMapper).insert(sessionCaptor.capture());
        RefreshSession replacement = sessionCaptor.getValue();

        assertThat(replacement.getParentId()).isEqualTo(currentSession.getId());
        assertThat(replacement.getFamilyId()).isEqualTo(currentSession.getFamilyId());
        assertThat(replacement.getDeviceId()).isEqualTo(currentSession.getDeviceId());
        assertThat(replacement.getUserId()).isEqualTo(currentSession.getUserId());
        assertThat(result.getRefreshToken()).isNotBlank().isNotEqualTo(currentToken);
        verify(refreshSessionMapper).markRotated(
                currentSession.getId(),
                replacement.getId(),
                NOW);
        verify(jwtService).issueAccessToken(loginDto);
    }

    @Test
    void revokesFamilyWhenConsumedTokenIsReused() throws Exception {
        RefreshSessionMapper refreshSessionMapper = mock(RefreshSessionMapper.class);
        when(refreshSessionMapper.findByTokenHash(any())).thenAnswer(call -> refreshSessionMapper.findByTokenHashForUpdate(call.getArgument(0)));
        UserMapper userMapper = mock(UserMapper.class);
        JwtService jwtService = mock(JwtService.class);
        String reusedToken = "already-consumed-refresh-token";
        RefreshSession consumedSession = activeSession(reusedToken);
        consumedSession.setConsumedAt(NOW.minusSeconds(1));

        when(refreshSessionMapper.findByTokenHashForUpdate(sha256(reusedToken)))
                .thenReturn(Optional.of(consumedSession));

        RefreshSessionService refreshSessionService = new RefreshSessionService(
                refreshSessionMapper,
                userMapper,
                jwtService, families(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                THIRTY_DAYS_IN_SECONDS);

        assertThatThrownBy(() -> refreshSessionService.rotate(reusedToken, null))
                .isInstanceOf(RefreshTokenReuseException.class);

        verify(refreshSessionMapper).revokeFamily(
                consumedSession.getFamilyId(),
                NOW,
                "REUSE");
    }

    @Test
    void revokesCurrentDeviceFamilyOnLogout() throws Exception {
        RefreshSessionMapper refreshSessionMapper = mock(RefreshSessionMapper.class);
        when(refreshSessionMapper.findByTokenHash(any())).thenAnswer(call -> refreshSessionMapper.findByTokenHashForUpdate(call.getArgument(0)));
        UserMapper userMapper = mock(UserMapper.class);
        JwtService jwtService = mock(JwtService.class);
        String refreshToken = "current-device-refresh-token";
        RefreshSession currentSession = activeSession(refreshToken);

        when(refreshSessionMapper.findByTokenHashForUpdate(sha256(refreshToken)))
                .thenReturn(Optional.of(currentSession));

        RefreshSessionService refreshSessionService = new RefreshSessionService(
                refreshSessionMapper,
                userMapper,
                jwtService, families(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                THIRTY_DAYS_IN_SECONDS);

        refreshSessionService.logout(refreshToken, currentSession.getFamilyId().toString(), null);

        verify(refreshSessionMapper).revokeFamily(
                currentSession.getFamilyId(),
                NOW,
                "LOGOUT");
    }

    @Test
    void rejectsMissingCredentialsWithoutReportingLogoutSuccess() {
        RefreshSessionMapper refreshSessionMapper = mock(RefreshSessionMapper.class);
        when(refreshSessionMapper.findByTokenHash(any())).thenAnswer(call -> refreshSessionMapper.findByTokenHashForUpdate(call.getArgument(0)));
        RefreshSessionService refreshSessionService = new RefreshSessionService(
                refreshSessionMapper,
                mock(UserMapper.class),
                mock(JwtService.class), families(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                THIRTY_DAYS_IN_SECONDS);

        assertThatThrownBy(() -> refreshSessionService.logout(null, null, null)).isInstanceOf(com.concordia.cloudcowork.core.identity.exception.InvalidRefreshTokenException.class);
        assertThatThrownBy(() -> refreshSessionService.logout("  ", null, null)).isInstanceOf(com.concordia.cloudcowork.core.identity.exception.InvalidRefreshTokenException.class);

        verify(refreshSessionMapper, never()).revokeFamily(any(), any(), any());
    }

    @Test
    void rejectsUnknownCookieWithoutReportingLogoutSuccess() throws Exception {
        RefreshSessionMapper refreshSessionMapper = mock(RefreshSessionMapper.class);
        when(refreshSessionMapper.findByTokenHash(any())).thenAnswer(call -> refreshSessionMapper.findByTokenHashForUpdate(call.getArgument(0)));
        String unknownToken = "unknown-refresh-token";
        when(refreshSessionMapper.findByTokenHashForUpdate(sha256(unknownToken)))
                .thenReturn(Optional.empty());

        RefreshSessionService refreshSessionService = new RefreshSessionService(
                refreshSessionMapper,
                mock(UserMapper.class),
                mock(JwtService.class), families(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                THIRTY_DAYS_IN_SECONDS);

        assertThatThrownBy(() -> refreshSessionService.logout(unknownToken, null, null)).isInstanceOf(com.concordia.cloudcowork.core.identity.exception.InvalidRefreshTokenException.class);

        verify(refreshSessionMapper, never()).revokeFamily(any(), any(), any());
    }

    private LoginDto login() { var dto = new LoginDto(); dto.setId(1001); return dto; }
    private LoginSessionService families() {
        var sessions = mock(LoginSessionService.class);
        when(sessions.create(org.mockito.ArgumentMatchers.anyLong(), any())).thenReturn(UUID.randomUUID().toString());
        when(sessions.lock(any())).thenAnswer(call -> {
            var family = new com.concordia.cloudcowork.core.identity.model.entity.LoginSession();
            family.setId(call.getArgument(0)); family.setUserId(1001L); family.setExpiresAt(NOW.plusSeconds(THIRTY_DAYS_IN_SECONDS));
            return family;
        });
        return sessions;
    }
    @Test void cookieFromAnotherFamilyIsNeitherRotatedNorRevoked() throws Exception {
        var mapper = mock(RefreshSessionMapper.class);
        var sessions = families();
        var cookie = activeSession("new-account-cookie");
        when(mapper.findByTokenHash(any())).thenReturn(Optional.of(cookie));
        var service = new RefreshSessionService(mapper, mock(UserMapper.class), mock(JwtService.class), sessions,
                Clock.fixed(NOW, ZoneOffset.UTC), THIRTY_DAYS_IN_SECONDS);
        String oldSid = UUID.randomUUID().toString();
        assertThatThrownBy(() -> service.rotate("new-account-cookie", oldSid)).isInstanceOf(com.concordia.cloudcowork.core.identity.exception.SessionChangedException.class);
        assertThatThrownBy(() -> service.logout("new-account-cookie", oldSid, oldSid)).isInstanceOf(com.concordia.cloudcowork.core.identity.exception.SessionChangedException.class);
        verify(mapper, never()).findByTokenHashForUpdate(any());
        verify(mapper, never()).revokeFamily(any(), any(), any());
        verify(sessions, never()).lock(any());
    }

    private RefreshSession activeSession(String rawToken) throws Exception {
        RefreshSession refreshSession = new RefreshSession();
        refreshSession.setId(UUID.randomUUID());
        refreshSession.setFamilyId(UUID.randomUUID());
        refreshSession.setUserId(1001);
        refreshSession.setTokenHash(sha256(rawToken));
        refreshSession.setDeviceId(UUID.randomUUID());
        refreshSession.setIssuedAt(NOW.minusSeconds(60));
        refreshSession.setExpiresAt(NOW.plusSeconds(THIRTY_DAYS_IN_SECONDS));
        return refreshSession;
    }

    private byte[] sha256(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
    }
}
