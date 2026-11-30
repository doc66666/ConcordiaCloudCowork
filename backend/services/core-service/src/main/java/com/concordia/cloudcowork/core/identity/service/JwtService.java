package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class JwtService {

    private final JwtEncoder jwtEncoder;
    private final Clock clock;
    private final String issuer;
    private final long accessTokenTtlSeconds;

    public JwtService(
            JwtEncoder jwtEncoder,
            Clock clock,
            @Value("${app.jwt.issuer}") String issuer,
            @Value("${app.jwt.access-token-ttl-seconds}") long accessTokenTtlSeconds) {
        if (accessTokenTtlSeconds <= 0) {
            throw new IllegalArgumentException("JWT access-token TTL must be positive");
        }
        this.jwtEncoder = jwtEncoder;
        this.clock = clock;
        this.issuer = issuer;
        this.accessTokenTtlSeconds = accessTokenTtlSeconds;
    }

    public void issueAccessToken(LoginDto loginDto) {
        if (loginDto.getSessionId() == null) throw new IllegalArgumentException("Login session is required");
        Instant issuedAt = clock.instant();
        Instant expiresAt = issuedAt.plusSeconds(accessTokenTtlSeconds);

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(Long.toString(loginDto.getId()))
                .claim("sid", loginDto.getSessionId())
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .id(UUID.randomUUID().toString())
                .build();

        JwsHeader header = JwsHeader
                .with(SignatureAlgorithm.RS256)
                .type("JWT")
                .build();

        String accessToken = jwtEncoder
                .encode(JwtEncoderParameters.from(header, claims))
                .getTokenValue();

        loginDto.setAccessToken(accessToken);
        loginDto.setTokenType("Bearer");
        loginDto.setExpiresIn(accessTokenTtlSeconds);
    }
}
