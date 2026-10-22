package com.concordia.cloudcowork.core.chat;

import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalChatControllerTest {
    @Test void requiresServiceTokenActiveUserAndCurrentMembership() {
        var references = mock(ReferenceDataService.class);
        var workspaces = mock(WorkspaceMapper.class);
        var controller = new InternalChatController(references, workspaces, "correct-service-token");
        var jwt = Jwt.withTokenValue("unit-test").header("alg", "RS256").subject("7").build();
        assertEquals(403, controller.context(jwt, "wrong", null, null).getStatusCode().value());
        verifyNoInteractions(references, workspaces);
        var user = new User(); user.setStatus(UserStatus.ACTIVE); user.setId(7L);
        when(references.findUser(7)).thenReturn(Optional.of(user));
        assertEquals(200, controller.context(jwt, "correct-service-token", null, null).getStatusCode().value());
        when(workspaces.findVisibleById(42, 7)).thenReturn(Optional.empty());
        assertEquals(403, controller.context(jwt, "correct-service-token", 42L, null).getStatusCode().value());
        verify(workspaces).findVisibleById(42, 7);
        user.setStatus(UserStatus.DISABLED);
        assertEquals(403, controller.context(jwt, "correct-service-token", null, null).getStatusCode().value());
    }
}
