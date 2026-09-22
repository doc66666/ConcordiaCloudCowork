package com.concordia.cloudcowork.core.identity.config;

import com.concordia.cloudcowork.core.identity.service.AccessTokenBlacklistValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import java.io.IOException;
import java.io.InputStream;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.Objects;

@Configuration
public class IdentityConfig {
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public RSAPublicKey jwtPublicKey(
            @Value("${app.jwt.public-key-location}") Resource publicKeyResource)
            throws IOException {
        try (InputStream inputStream = publicKeyResource.getInputStream()) {
            return Objects.requireNonNull(
                    RsaKeyConverters.x509().convert(inputStream),
                    "JWT public key could not be loaded");
        }
    }

    @Bean
    public RSAPrivateKey jwtPrivateKey(
            @Value("${app.jwt.private-key-location}") Resource privateKeyResource)
            throws IOException {
        try (InputStream inputStream = privateKeyResource.getInputStream()) {
            return Objects.requireNonNull(
                    RsaKeyConverters.pkcs8().convert(inputStream),
                    "JWT private key could not be loaded");
        }
    }

    @Bean
    public JwtEncoder jwtEncoder(
            RSAPublicKey publicKey,
            RSAPrivateKey privateKey) {
        return NimbusJwtEncoder
                .withKeyPair(publicKey, privateKey)
                .algorithm(SignatureAlgorithm.RS256)
                .build();
    }

    @Bean
    public JwtDecoder jwtDecoder(
            RSAPublicKey publicKey,
            AccessTokenBlacklistValidator accessTokenBlacklistValidator,
            @Value("${app.jwt.issuer}") String issuer) {
        NimbusJwtDecoder jwtDecoder = NimbusJwtDecoder
                .withPublicKey(publicKey)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();
        OAuth2TokenValidator<org.springframework.security.oauth2.jwt.Jwt>
                issuerAndTimestampValidator =
                JwtValidators.createDefaultWithIssuer(issuer);
        jwtDecoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                issuerAndTimestampValidator,
                accessTokenBlacklistValidator));
        return jwtDecoder;
    }
}
