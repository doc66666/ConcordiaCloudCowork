package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentMoveDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentRenameDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.impl.DocumentServiceImpl;
import com.concordia.cloudcowork.core.file.exception.FileEditBusyException;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Optional;
import static com.concordia.cloudcowork.core.shared.cache.ReferenceDataTestSupport.references;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DocumentFileLeaseGuardTest {
    private final DocumentMapper mapper=mock(DocumentMapper.class);
    private final DocumentServiceImpl service=new DocumentServiceImpl(mapper,mock(WorkSpaceService.class),
            Clock.systemUTC(),1000,references(null,null,null,mapper));

    private void activeAgentInFolder() {
        var folder=new DocumentNode(); folder.setId(10L); folder.setWorkspaceId(7L);
        folder.setPath("w7.n10"); folder.setType(DocumentNodeType.FOLDER); folder.setRowVersion(0L);
        when(mapper.findById(7L,10L)).thenReturn(Optional.of(folder));
        when(mapper.countSubtreeUpTo(7L,"w7.n10",1001)).thenReturn(2);
        when(mapper.hasActiveAgentLeaseInSubtree(7L,"w7.n10")).thenReturn(true);
    }
    @Test void parentDeleteCannotBypassAnAgentLeaseOnAChild() {
        activeAgentInFolder();
        assertThrows(FileEditBusyException.class,()->service.deleteNode(1L,7L,10L,0L));
        var order=inOrder(mapper);
        order.verify(mapper).lockSubtreeForFileEdits(7L,"w7.n10");
        order.verify(mapper).hasActiveAgentLeaseInSubtree(7L,"w7.n10");
        verify(mapper,never()).queueFileCleanup(any(),any());
        verify(mapper,never()).deleteSubtree(any(),any(),any(),any(),anyInt());
    }
    @Test void renameAndMoveRefuseAnAgentLeaseBeforeChangingTheTree() {
        activeAgentInFolder();
        var rename=new DocumentRenameDto(); rename.setName("new"); rename.setRowVersion(0L);
        assertThrows(FileEditBusyException.class,()->service.renameNode(1L,7L,10L,rename));
        var target=new DocumentNode(); target.setId(20L); target.setPath("w7.n20"); target.setType(DocumentNodeType.FOLDER);
        when(mapper.findById(7L,20L)).thenReturn(Optional.of(target));
        var move=new DocumentMoveDto(); move.setTargetParentId(20L); move.setRowVersion(0L);
        assertThrows(FileEditBusyException.class,()->service.moveNode(1L,7L,10L,move));
        verify(mapper,never()).renameNode(any(),any(),any(),any(),any());
        verify(mapper,never()).moveNode(any(),any(),any(),any(),any(),any(),any());
    }
}
