package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.exception.DocumentNotFoundException;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import com.concordia.cloudcowork.core.document.service.DocumentAccessService;
import org.springframework.stereotype.Service;

@Service
public class DocumentAccessServiceImpl implements DocumentAccessService {
    private final DocumentMapper documents;

    public DocumentAccessServiceImpl(DocumentMapper documents) { this.documents = documents; }

    @Override
    public DocumentAccessDto findReadableAccess(Long userId, Long workspaceId, Long documentId) {
        if (userId == null || userId <= 0 || workspaceId == null || workspaceId <= 0
                || documentId == null || documentId <= 0) {
            throw new DocumentNotFoundException();
        }
        // JOIN / 权限租约复核：一条 SQL 获取同一快照的角色、状态和空间版本。
        // 独立的基础实体缓存不能证明角色与版本来自同一次提交，不能用于此最终准入。
        return documents.findReadableDocumentAccess(userId, workspaceId, documentId)
                .orElseThrow(DocumentNotFoundException::new);
    }
}
