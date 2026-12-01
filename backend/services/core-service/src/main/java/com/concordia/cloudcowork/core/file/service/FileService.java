package com.concordia.cloudcowork.core.file.service;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;
import java.util.UUID;

public interface FileService {
    DocumentNode upload(long userId, long workspaceId, Long parentId, MultipartFile file);
    Resource download(long userId, long workspaceId, long nodeId);
    Resource download(long userId, long workspaceId, long nodeId, Long rowVersion);
    Resource download(long userId, long workspaceId, long nodeId, Long rowVersion, Long maxBytes);
    DocumentNode metadata(long userId, long workspaceId, long nodeId);
    DocumentNode replace(long userId, long workspaceId, long nodeId, long rowVersion, UUID leaseToken, MultipartFile file);
}
