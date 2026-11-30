package com.concordia.cloudcowork.core.document.service;

import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;

public interface DocumentAccessService {
    DocumentAccessDto findReadableAccess(Long userId, Long workspaceId, Long documentId);
}
