package com.concordia.cloudcowork.core.identity.config;

import com.concordia.cloudcowork.core.shared.model.vo.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        // 此精确内部路由由 Controller 校验独立的服务凭据，不接受用户 JWT 冒充服务。
                        .requestMatchers(HttpMethod.GET, "/internal/v1/documents/*/access").permitAll()
                        .requestMatchers(HttpMethod.POST, "/internal/v1/documents/*/recovery-notification").permitAll()
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/auth/login",
                                "/api/v1/auth/register",
                                "/api/v1/auth/refresh",
                                "/api/v1/auth/logout")
                        .permitAll()
                        .requestMatchers("/actuator/health/**")
                        .permitAll()
                        .anyRequest()
                        .authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint((request, response, exception) ->
                                writeError(
                                        response,
                                        objectMapper,
                                        stateUnavailable(exception) ? 503 : HttpServletResponse.SC_UNAUTHORIZED,
                                        stateUnavailable(exception) ? "AUTH_STATE_UNAVAILABLE" : "UNAUTHORIZED",
                                        stateUnavailable(exception) ? "Authentication temporarily unavailable; please retry" : "Authentication is required or the access token is invalid")))
                .exceptionHandling(exceptions -> exceptions
                        .accessDeniedHandler((request, response, exception) ->
                                writeError(
                                        response,
                                        objectMapper,
                                        HttpServletResponse.SC_FORBIDDEN,
                                        "FORBIDDEN",
                                        "You do not have permission to access this resource")));

        return http.build();
    }

    private void writeError(
            HttpServletResponse response,
            ObjectMapper objectMapper,
            int status,
            String code,
            String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(
                response.getWriter(),
                ApiResponse.fail(code, message));
    }

    private static boolean stateUnavailable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.security.oauth2.jwt.JwtValidationException validation
                    && validation.getErrors().stream().anyMatch(error -> "auth_state_unavailable".equals(error.getErrorCode()))) return true;
            if (t instanceof com.concordia.cloudcowork.core.identity.exception.SessionStateUnavailableException
                    || t instanceof org.springframework.dao.DataAccessException) return true;
        }
        return false;
    }
}
