package com.concordia.cloudcowork.core.shared.cache;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.identity.mapper.UserMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMemberMapper;
import org.mockito.Answers;
import static org.mockito.Mockito.mock;

/** 旧业务规则/SQL 测试隔离 Redis；缓存行为另由真实 Redis 测试覆盖。 */
public final class ReferenceDataTestSupport {
    private ReferenceDataTestSupport() { }
    public static ReferenceDataService references(UserMapper users, WorkspaceMapper workspaces,
            WorkspaceMemberMapper members, DocumentMapper documents) {
        return mock(ReferenceDataService.class, call -> switch (call.getMethod().getName()) {
            case "findUserByEmail" -> users.findByEmailNormalized(call.getArgument(0));
            case "findVisibleWorkspace" -> workspaces.findVisibleById(call.getArgument(0), call.getArgument(1));
            case "findMember" -> members.findByWorkspaceAndUser(call.getArgument(0), call.getArgument(1));
            case "findDocument" -> documents.findById(call.getArgument(0), call.getArgument(1));
            case "findReadableAccess" -> documents.findReadableDocumentAccess(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            case "findTicketData" -> documents.findReadableTicketData(call.getArgument(0), call.getArgument(1));
            default -> Answers.RETURNS_DEFAULTS.answer(call);
        });
    }
}
