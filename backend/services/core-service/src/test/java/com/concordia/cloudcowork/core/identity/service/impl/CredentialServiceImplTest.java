package com.concordia.cloudcowork.core.identity.service.impl;
import static org.mockito.ArgumentMatchers.any;

import com.concordia.cloudcowork.core.identity.exception.InvalidCredentialsException;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.dto.LoginRequestDto;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.identity.service.JwtService;
import com.concordia.cloudcowork.core.identity.service.LoginRateLimiter;
import com.concordia.cloudcowork.core.identity.service.RefreshSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

class CredentialServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-09-21T12:00:00Z");
    private static final String EMAIL = "alice@concordia.local";
    private static final String RAW_PASSWORD = "DevPass123!";

    private UserMapper userMapper;
    private PasswordEncoder passwordEncoder;
    private JwtService jwtService;
    private LoginRateLimiter loginRateLimiter;
    private RefreshSessionService refreshSessionService;
    private CredentialServiceImpl credentialService;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        passwordEncoder = new BCryptPasswordEncoder(4);
        jwtService = mock(JwtService.class);
        loginRateLimiter = mock(LoginRateLimiter.class);
        refreshSessionService = mock(RefreshSessionService.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        credentialService = new CredentialServiceImpl(
                userMapper,
                passwordEncoder,
                clock,
                jwtService,
                loginRateLimiter,
                refreshSessionService);
    }

    @Test
    void returnsUserWhenEmailPasswordAndAccountStateAreValid() {
        when(userMapper.findLoginCredentialByEmailNormalized(EMAIL))
                .thenReturn(Optional.of(row(UserStatus.ACTIVE, null)));
        when(userMapper.clearLoginFailures(1001, NOW)).thenReturn(1);
        when(refreshSessionService.createInitialSession(any(LoginDto.class)))
                .thenReturn("refresh-token-secret");

        LoginDto loginDto = credentialService.login(new LoginRequestDto(
                "  Alice@Concordia.Local  ",
                RAW_PASSWORD));

        assertThat(loginDto.getId()).isEqualTo(1001);
        assertThat(loginDto.getEmail()).isEqualTo("Alice@Concordia.Local");
        assertThat(loginDto.getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(loginDto.getRefreshToken()).isEqualTo("refresh-token-secret");
        verify(loginRateLimiter).checkAndRecordAttempt(EMAIL);
        verify(userMapper).clearLoginFailures(1001, NOW);
        verify(loginRateLimiter).clear(EMAIL);
        verify(jwtService).issueAccessToken(loginDto);
        verify(refreshSessionService).createInitialSession(any(LoginDto.class));
    }

    @Test
    void rejectsUnknownEmail() {
        when(userMapper.findLoginCredentialByEmailNormalized(EMAIL))
                .thenReturn(Optional.empty());

        assertInvalidCredentials(new LoginRequestDto(EMAIL, RAW_PASSWORD));
    }

    @Test
    void rejectsWrongPassword() {
        when(userMapper.findLoginCredentialByEmailNormalized(EMAIL))
                .thenReturn(Optional.of(row(UserStatus.ACTIVE, null)));

        assertInvalidCredentials(new LoginRequestDto(EMAIL, "wrong-password"));
        verify(userMapper).recordLoginFailure(
                1001,
                10,
                NOW,
                NOW.plus(Duration.ofMinutes(30)));
    }

    @Test
    void rejectsDisabledUser() {
        when(userMapper.findLoginCredentialByEmailNormalized(EMAIL))
                .thenReturn(Optional.of(row(UserStatus.DISABLED, null)));

        assertInvalidCredentials(new LoginRequestDto(EMAIL, RAW_PASSWORD));
        verify(userMapper, never()).recordLoginFailure(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void rejectsTemporarilyLockedCredential() {
        when(userMapper.findLoginCredentialByEmailNormalized(EMAIL))
                .thenReturn(Optional.of(row(UserStatus.ACTIVE, NOW.plusSeconds(60))));

        assertInvalidCredentials(new LoginRequestDto(EMAIL, RAW_PASSWORD));
        verify(userMapper, never()).recordLoginFailure(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }

    private void assertInvalidCredentials(LoginRequestDto request) {
        assertThatThrownBy(() -> credentialService.login(request))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Email or password is incorrect");
        verifyNoInteractions(jwtService);
        verifyNoInteractions(refreshSessionService);
        verify(loginRateLimiter).checkAndRecordAttempt(EMAIL);
        verify(loginRateLimiter, never()).clear(EMAIL);
    }

    private LoginDto row(UserStatus status, Instant lockedUntil) {
        LoginDto loginDto = new LoginDto();
        loginDto.setId(1001);
        loginDto.setEmail("Alice@Concordia.Local");
        loginDto.setDisplayName("Alice Developer");
        loginDto.setStatus(status);
        loginDto.setCreatedAt(NOW.minusSeconds(3600));
        loginDto.setPasswordHash(passwordEncoder.encode(RAW_PASSWORD));
        loginDto.setLockedUntil(lockedUntil);
        return loginDto;
    }
}
