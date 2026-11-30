package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.controller.InternalDocumentAccessController;
import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.handler.DocumentExceptionHandler;
import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.core.document.service.DocumentAccessService;
import com.concordia.cloudcowork.core.identity.config.SecurityConfig;
import com.concordia.cloudcowork.core.shared.handler.GlobalExceptionHandler;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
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
import java.util.Map;
import com.concordia.cloudcowork.core.chat.ChatDeliveryService;
import com.concordia.cloudcowork.core.identity.service.LoginSessionService;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InternalDocumentAccessControllerTest {
    static final String URL = "/internal/v1/documents/10/access?userId=8&workspaceId=7&sessionId=11111111-1111-4111-8111-111111111111";
    AnnotationConfigWebApplicationContext context;
    MockMvc mvc;
    DocumentAccessService service;

    @Configuration @EnableWebMvc @EnableWebSecurity
    @Import({SecurityConfig.class, InternalDocumentAccessController.class, DocumentExceptionHandler.class, GlobalExceptionHandler.class})
    static class Config {
        @Bean LoginSessionService sessions() { var sessions = mock(LoginSessionService.class); when(sessions.isActive(anyString(), anyLong())).thenReturn(true); return sessions; }
        @Bean DocumentAccessService service() { return mock(DocumentAccessService.class); }
        @Bean ChatDeliveryService chat() { return mock(ChatDeliveryService.class); }
        @Bean JwtDecoder decoder() { return mock(JwtDecoder.class); }
        @Bean ObjectMapper json() { return JsonMapper.builder().build(); }
    }
    @BeforeEach void start() {
        context = new AnnotationConfigWebApplicationContext(); context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("app.realtime.internal-service-token", "service-test-key")));
        context.register(Config.class); context.refresh(); service = context.getBean(DocumentAccessService.class);
        when(context.getBean(JwtDecoder.class).decode("user-access")).thenReturn(Jwt.withTokenValue("user-access")
                .header("alg", "HS256").subject("8").build());
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(context.getBean(FilterChainProxy.class)).build();
    }
    @AfterEach void stop() { context.close(); }

    @Test void missingOrWrongServiceCredentialCannotSpoofUserIdAndUserJwtIsInsufficient() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isForbidden());
        mvc.perform(get(URL).header("X-Internal-Service-Token", "wrong")).andExpect(status().isForbidden());
        mvc.perform(get(URL).header("Authorization", "Bearer user-access")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }
    @Test void serviceCredentialReturnsMinimalFreshAccessWithoutRequiringUserJwt() throws Exception {
        var access = new DocumentAccessDto(); access.setDocumentId(10L); access.setWorkspaceId(7L);
        access.setRole("EDITOR"); access.setPermissionVersion(20L);
        when(service.findReadableAccess(8L, 7L, 10L)).thenReturn(access);
        mvc.perform(get(URL).header("X-Internal-Service-Token", "service-test-key"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("OK")).andExpect(jsonPath("$.data.role").value("EDITOR"))
                .andExpect(jsonPath("$.data.permissionVersion").value(20));
    }
    @Test void inaccessibleDocumentUsesExistingErrorEnvelope() throws Exception {
        when(service.findReadableAccess(8L, 7L, 10L)).thenThrow(new DocumentNotFoundException());
        mvc.perform(get(URL).header("X-Internal-Service-Token", "service-test-key"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("DOCUMENT_NOT_FOUND"));
    }
    @Test void emptyConfiguredCredentialDisablesInternalEndpoint() {
        var controller = new InternalDocumentAccessController(service, mock(ChatDeliveryService.class), mock(LoginSessionService.class), "");
        org.junit.jupiter.api.Assertions.assertEquals(403, controller.access(10L, 8L, 7L, "11111111-1111-4111-8111-111111111111", "").getStatusCode().value());
        verifyNoInteractions(service);
    }
    @Test void recoveryHandoffRequiresServiceIdentityAndValidTerminalStatus() throws Exception {
        String url="/internal/v1/documents/10/recovery-notification";
        String payload="{\"recoveryId\":\"227c602c-9dd6-40e7-93df-a2365d49e745\",\"status\":\"FAILED\"}";
        mvc.perform(post(url).contentType("application/json").content(payload)).andExpect(status().isForbidden());
        mvc.perform(post(url).header("Authorization","Bearer user-access").contentType("application/json").content(payload))
                .andExpect(status().isForbidden());
        mvc.perform(post(url).header("X-Internal-Service-Token","service-test-key").contentType("application/json").content(payload.replace("FAILED","PENDING")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(context.getBean(ChatDeliveryService.class));
        mvc.perform(post(url).header("X-Internal-Service-Token","service-test-key").contentType("application/json").content(payload))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.accepted").value(true));
        verify(context.getBean(ChatDeliveryService.class)).recoveryCompleted(eq(10L),any());
    }
}
