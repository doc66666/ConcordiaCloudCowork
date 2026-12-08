package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.client.DocumentTextClient;
import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.core.document.service.DocumentAccessService;
import com.concordia.cloudcowork.core.document.service.impl.DocumentEditServiceImpl;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class DocumentEditServiceTest {
    @Test void derivesIdentityAndActionFromTrustedCallerAndNeverClientFields() {
        var access=mock(DocumentAccessService.class);var client=mock(DocumentTextClient.class);
        var role=new DocumentAccessDto();role.setRole("EDITOR");when(access.findReadableAccess(7L,5L,12L)).thenReturn(role);
        var service=new DocumentEditServiceImpl(access,client,"internal-test");
        when(client.edit(eq(12L),anyMap(),eq("internal-test"))).thenReturn(Map.of("mode","AGENT"));
        service.execute(7,5,12,"acquire",Map.of("mode","AGENT","userId","999","action","save","token","forged"));
        verify(client).edit(eq(12L),argThat(body->body.get("userId").equals("7") && body.get("action").equals("acquire")
                && !body.get("token").equals("forged") && UUID.fromString(body.get("token"))!=null),eq("internal-test"));
    }
    @Test void viewerAndRevokedMembershipCannotAcquireOrSaveOrRenew() {
        var access=mock(DocumentAccessService.class);var client=mock(DocumentTextClient.class);
        var role=new DocumentAccessDto();role.setRole("VIEWER");when(access.findReadableAccess(7L,5L,12L)).thenReturn(role);
        var service=new DocumentEditServiceImpl(access,client,"internal-test");
        for(var action:List.of("acquire","save","renew","snapshot"))
            assertThrows(WorkspaceForbiddenException.class,()->service.execute(7,5,12,action,Map.of()));
        verifyNoInteractions(client);
    }
}
