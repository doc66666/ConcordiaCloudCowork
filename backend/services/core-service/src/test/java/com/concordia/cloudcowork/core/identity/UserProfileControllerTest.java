package com.concordia.cloudcowork.core.identity;

import com.concordia.cloudcowork.core.identity.controller.UserProfileController;
import com.concordia.cloudcowork.core.identity.mapper.UserProfileMapper;
import com.concordia.cloudcowork.core.identity.model.entity.User;
import com.concordia.cloudcowork.core.identity.model.enums.UserStatus;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.model.entity.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserProfileControllerTest {
    @Test void requiresMembershipBeforeDisclosingProfilesAndBoundsQueries() {
        var profiles=mock(UserProfileMapper.class);
        var spaces=mock(WorkspaceMapper.class);
        var refs=mock(ReferenceDataService.class);
        var controller=new UserProfileController(profiles,spaces,refs,"service-token");
        var jwt=Jwt.withTokenValue("test").header("alg","RS256").subject("7").build();
        var user=new User();user.setStatus(UserStatus.ACTIVE);
        when(refs.findUser(7)).thenReturn(Optional.of(user));
        when(spaces.findVisibleById(42,7)).thenReturn(Optional.empty());
        assertEquals(403,controller.people(jwt,42,List.of(8L)).getStatusCode().value());
        verifyNoInteractions(profiles);
        when(spaces.findVisibleById(42,7)).thenReturn(Optional.of(new Workspace()));
        assertEquals(400,controller.people(jwt,42,List.of(-1L)).getStatusCode().value());
        assertEquals(400,controller.people(jwt,42,java.util.Collections.nCopies(101,8L)).getStatusCode().value());
        assertEquals(200,controller.people(jwt,42,List.of(8L,8L)).getStatusCode().value());
        verify(profiles).findProfiles(List.of(8L),42L);
    }

    @Test void internalLookupRequiresBothServiceCredentialAndActiveCaller() {
        var profiles=mock(UserProfileMapper.class);var refs=mock(ReferenceDataService.class);
        var controller=new UserProfileController(profiles,mock(WorkspaceMapper.class),refs,"service-token");
        var jwt=Jwt.withTokenValue("test").header("alg","RS256").subject("7").build();
        assertEquals(403,controller.chat(jwt,"wrong",List.of(8L)).getStatusCode().value());
        verifyNoInteractions(profiles,refs);
        var user=new User();user.setStatus(UserStatus.DISABLED);
        when(refs.findUser(7)).thenReturn(Optional.of(user));
        assertEquals(403,controller.chat(jwt,"service-token",List.of(8L)).getStatusCode().value());
        verifyNoInteractions(profiles);
        user.setStatus(UserStatus.ACTIVE);
        assertEquals(200,controller.chat(jwt,"service-token",List.of(8L)).getStatusCode().value());
        verify(profiles).findProfiles(List.of(8L),null);
    }
}
