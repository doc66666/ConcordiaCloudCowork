package com.concordia.cloudcowork.core.file.service;

import com.concordia.cloudcowork.core.file.model.entity.FileEditLease;
import com.concordia.cloudcowork.core.file.model.enums.FileEditMode;
import java.util.UUID;

public interface FileEditLeaseService {
    FileEditLease acquire(long userId,long workspaceId,long nodeId,UUID clientId,FileEditMode mode);
    FileEditLease renew(long userId,long workspaceId,long nodeId,UUID token);
    boolean release(long userId,long workspaceId,long nodeId,UUID token);
}
