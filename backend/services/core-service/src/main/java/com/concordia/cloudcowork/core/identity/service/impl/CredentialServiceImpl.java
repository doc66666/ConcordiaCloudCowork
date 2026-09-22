package com.concordia.cloudcowork.core.identity.service.impl;

import com.concordia.cloudcowork.core.identity.exception.InvalidCredentialsException;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import com.concordia.cloudcowork.core.identity.model.dto.LoginRequestDto;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.identity.service.CredentialService;
import com.concordia.cloudcowork.core.identity.service.JwtService;
import com.concordia.cloudcowork.core.identity.service.LoginRateLimiter;
import com.concordia.cloudcowork.core.identity.service.RefreshSessionService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

@Service
public final class CredentialServiceImpl implements CredentialService {

    private static final int MAX_FAILED_ATTEMPTS = 10;
    private static final Duration ACCOUNT_LOCK_DURATION = Duration.ofMinutes(30);

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;
    private final JwtService jwtService;
    private final LoginRateLimiter loginRateLimiter;
    private final RefreshSessionService refreshSessionService;

    public CredentialServiceImpl(
            UserMapper userMapper,
            PasswordEncoder passwordEncoder,
            Clock clock,
            JwtService jwtService,
            LoginRateLimiter loginRateLimiter,
            RefreshSessionService refreshSessionService) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
        this.jwtService = jwtService;
        this.loginRateLimiter = loginRateLimiter;
        this.refreshSessionService = refreshSessionService;
    }

    @Override
    public LoginDto login(LoginRequestDto loginRequestDto) {
        String emailNormalized = loginRequestDto.getEmail()
                .strip()
                .toLowerCase(Locale.ROOT);

        loginRateLimiter.checkAndRecordAttempt(emailNormalized);

        Optional<LoginDto> queryResult =
                userMapper.findLoginCredentialByEmailNormalized(emailNormalized);

        if (queryResult.isEmpty()) {
            throw new InvalidCredentialsException();
        }

        LoginDto loginDto = queryResult.get();

        if (loginDto.getStatus() != UserStatus.ACTIVE) {
            throw new InvalidCredentialsException();
        }

        Instant now = clock.instant();
        if (loginDto.getLockedUntil() != null
                && now.isBefore(loginDto.getLockedUntil())) {
            throw new InvalidCredentialsException();
        }

        boolean passwordMatches = passwordEncoder.matches(
                loginRequestDto.getPassword(),
                loginDto.getPasswordHash());
        if (!passwordMatches) {
            userMapper.recordLoginFailure(
                    loginDto.getId(),
                    MAX_FAILED_ATTEMPTS,
                    now,
                    now.plus(ACCOUNT_LOCK_DURATION));
            throw new InvalidCredentialsException();
        }

        int updatedCredentials = userMapper.clearLoginFailures(loginDto.getId(), now);
        if (updatedCredentials != 1) {
            throw new IllegalStateException(
                    "Expected to clear one login credential, but updated "
                            + updatedCredentials);
        }

        jwtService.issueAccessToken(loginDto);
        loginRateLimiter.clear(emailNormalized);
        loginDto.setRefreshToken(
                refreshSessionService.createInitialSession(loginDto.getId()));
        return loginDto;
    }
}
