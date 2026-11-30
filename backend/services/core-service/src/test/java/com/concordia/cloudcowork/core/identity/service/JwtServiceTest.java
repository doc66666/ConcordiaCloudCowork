package com.concordia.cloudcowork.core.identity.service;

import com.concordia.cloudcowork.core.identity.model.dto.LoginDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class JwtServiceTest {

    private static final String ISSUER = "https://auth.concordia.local";
    private static final long TWENTY_FOUR_HOURS_IN_SECONDS = 86_400;

    private JwtService jwtService;
    private JwtDecoder jwtDecoder;

    @BeforeEach
    void setUp() throws NoSuchAlgorithmException {
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(2048);
        KeyPair keyPair = keyPairGenerator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();
        RSAPrivateKey privateKey = (RSAPrivateKey) keyPair.getPrivate();

        JwtEncoder jwtEncoder = NimbusJwtEncoder
                .withKeyPair(publicKey, privateKey)
                .algorithm(SignatureAlgorithm.RS256)
                .build();

        NimbusJwtDecoder decoder = NimbusJwtDecoder
                .withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(ISSUER));
        jwtDecoder = decoder;

        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        jwtService = new JwtService(
                jwtEncoder,
                clock,
                ISSUER,
                TWENTY_FOUR_HOURS_IN_SECONDS);
    }

    @Test
    void issuesVerifiableAccessTokenThatExpiresAfterTwentyFourHours() {
        LoginDto loginDto = new LoginDto();
        loginDto.setSessionId("11111111-1111-4111-8111-111111111111");
        loginDto.setId(1001);

        jwtService.issueAccessToken(loginDto);

        Jwt decodedJwt = jwtDecoder.decode(loginDto.getAccessToken());

        assertThat(decodedJwt.getSubject()).isEqualTo("1001");
        assertThat(decodedJwt.getIssuer().toString()).isEqualTo(ISSUER);
        assertThat(decodedJwt.getId()).isNotBlank();
        assertThat(Duration.between(
                decodedJwt.getIssuedAt(),
                decodedJwt.getExpiresAt()).getSeconds())
                .isEqualTo(TWENTY_FOUR_HOURS_IN_SECONDS);
        assertThat(loginDto.getTokenType()).isEqualTo("Bearer");
        assertThat(loginDto.getExpiresIn()).isEqualTo(TWENTY_FOUR_HOURS_IN_SECONDS);
    }
}
