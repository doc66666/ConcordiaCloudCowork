package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.controller.WsTicketController;
import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.WsTicketUnavailableException;
import com.concordia.cloudcowork.core.document.handler.DocumentExceptionHandler;
import com.concordia.cloudcowork.core.document.model.vo.WsTicketVo;
import com.concordia.cloudcowork.core.document.service.WsTicketService;
import com.concordia.cloudcowork.core.identity.config.SecurityConfig;
import com.concordia.cloudcowork.core.shared.handler.GlobalExceptionHandler;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WsTicketControllerTest {
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    private WsTicketService service;
    private static final String URL = "/api/v1/documents/10/ws-tickets";
    private static final String BODY = """
            {"deviceId":"4ca1f0c4-32b7-4c32-9e9f-9b50745db873",
             "clientInstanceId":"36fa3dc2-dc84-4cab-a9a2-0cf3440c167f"}
            """;

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, WsTicketController.class, DocumentExceptionHandler.class,
            GlobalExceptionHandler.class})
    static class Config {
        @Bean WsTicketService service() { return mock(WsTicketService.class); }
        @Bean JwtDecoder decoder() { return mock(JwtDecoder.class); }
        @Bean ObjectMapper objectMapper() { return JsonMapper.builder().build(); }
    }

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(Config.class);
        context.refresh();
        service = context.getBean(WsTicketService.class);
        when(context.getBean(JwtDecoder.class).decode("valid-access"))
                .thenReturn(Jwt.withTokenValue("valid-access").header("alg", "HS256")
                        .subject("8").build());
        when(context.getBean(JwtDecoder.class).decode("invalid-access"))
                .thenThrow(new BadJwtException("invalid"));
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(FilterChainProxy.class)).build();
    }

    @AfterEach void close() { context.close(); }

    @Test
    void requiresAuthenticationAndRejectsInvalidJwt() throws Exception {
        mvc.perform(post(URL).contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(URL).header("Authorization", "Bearer invalid-access")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void returnsWrappedTicketWithNoStoreAndUsesAuthenticatedSubject() throws Exception {
        when(service.issueTicket(eq(8L), eq(10L), any(), any())).thenReturn(new WsTicketVo(
                "ws://127.0.0.1:8082/realtime?ticket=example", 30,
                Instant.parse("2026-10-04T08:00:30Z")));
        mvc.perform(post(URL).header("Authorization", "Bearer valid-access")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.expiresInSeconds").value(30))
                .andExpect(jsonPath("$.data.expiresAt").value("2026-10-04T08:00:30Z"))
                .andExpect(jsonPath("$.data.webSocketUrl").value("ws://127.0.0.1:8082/realtime?ticket=example"));
        verify(service).issueTicket(eq(8L), eq(10L), argThat(dto ->
                dto.getDeviceId().equals("4ca1f0c4-32b7-4c32-9e9f-9b50745db873")), any());
    }

    @Test
    void invalidBodyIsRejectedBeforeService() throws Exception {
        for (String body : new String[]{"{}", BODY.replace("4ca1f0c4", "bad")}) {
            mvc.perform(post(URL).header("Authorization", "Bearer valid-access")
                            .contentType("application/json").content(body))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void mapsInvisibleDocumentAndRedisFailureToBusinessResponses() throws Exception {
        when(service.issueTicket(anyLong(), anyLong(), any(), any())).thenThrow(new DocumentNotFoundException());
        mvc.perform(post(URL).header("Authorization", "Bearer valid-access")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"));
        doThrow(new WsTicketUnavailableException()).when(service).issueTicket(anyLong(), anyLong(), any(), any());
        mvc.perform(post(URL).header("Authorization", "Bearer valid-access")
                        .contentType("application/json").content(BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("WS_TICKET_UNAVAILABLE"));
    }
}
