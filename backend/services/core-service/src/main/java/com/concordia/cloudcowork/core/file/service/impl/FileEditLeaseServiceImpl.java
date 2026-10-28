package com.concordia.cloudcowork.core.file.service.impl;

import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import com.concordia.cloudcowork.core.file.exception.FileEditBusyException;
import com.concordia.cloudcowork.core.file.exception.FileEditLeaseLostException;
import com.concordia.cloudcowork.core.file.mapper.FileEditLeaseMapper;
import com.concordia.cloudcowork.core.file.model.entity.FileEditLease;
import com.concordia.cloudcowork.core.file.model.enums.FileEditMode;
import com.concordia.cloudcowork.core.file.service.FileEditLeaseService;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Set;
import java.util.UUID;

@Service
public class FileEditLeaseServiceImpl implements FileEditLeaseService {
    private final FileEditLeaseMapper leases;
    private final WorkspaceMapper workspaces;
    private final int seconds;

    public FileEditLeaseServiceImpl(FileEditLeaseMapper leases,WorkspaceMapper workspaces,
            @Value("${app.files.edit-lease-seconds:30}") int seconds) {
        if(seconds<3 || seconds>120) throw new IllegalArgumentException("File edit lease must be between 3 and 120 seconds");
        this.leases=leases; this.workspaces=workspaces; this.seconds=seconds;
    }

    @Override @Transactional
    public FileEditLease acquire(long userId,long workspaceId,long nodeId,UUID clientId,FileEditMode mode) {
        if(clientId==null || mode==null) throw new InvalidDocumentRequestException();
        requireEdit(userId,workspaceId);
        leases.lockNode(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
        // lockNode flushes MyBatis's local cache; permissions are reread after any lock wait.
        requireEdit(userId,workspaceId);
        var existing=leases.findClient(nodeId,userId,clientId.toString(),mode.name());
        // Retrying the same acquire is idempotent; a different tab/task has a different clientId.
        if(existing.isPresent()) return leases.renew(nodeId,userId,existing.get().getToken(),seconds)
                .orElseThrow(FileEditLeaseLostException::new);
        // Prune AFTER the active lookup, so a lease expiring during the lookup cannot leave
        // an expired same-client row that collides with the unique key of the new token.
        leases.deleteExpired(nodeId);
        if(leases.conflicts(nodeId,mode.name())) throw new FileEditBusyException();
        return leases.insert(UUID.randomUUID().toString(),nodeId,userId,clientId.toString(),mode.name(),seconds);
    }

    @Override @Transactional
    public FileEditLease renew(long userId,long workspaceId,long nodeId,UUID token) {
        if(token==null) throw new FileEditLeaseLostException();
        requireEdit(userId,workspaceId);
        leases.lockNode(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
        requireEdit(userId,workspaceId);
        // An expired token never revives, even if nobody has acquired a new lease yet.
        return leases.renew(nodeId,userId,token.toString(),seconds).orElseThrow(FileEditLeaseLostException::new);
    }

    @Override @Transactional
    public boolean release(long userId,long workspaceId,long nodeId,UUID token) {
        if(token==null) throw new FileEditLeaseLostException();
        // Release remains possible after permission revocation and deletion; it cannot grant access.
        // Only this authenticated user's matching token can be deleted.
        if(leases.lockNode(workspaceId,nodeId).isPresent()) leases.release(nodeId,userId,token.toString());
        return true;
    }

    private void requireEdit(long userId,long workspaceId) {
        var workspace=workspaces.findVisibleById(workspaceId,userId).orElseThrow(WorkspaceNotFoundException::new);
        if(!Set.of("OWNER","ADMIN","EDITOR").contains(workspace.getCurrentUserRole())) throw new WorkspaceForbiddenException();
    }
}
