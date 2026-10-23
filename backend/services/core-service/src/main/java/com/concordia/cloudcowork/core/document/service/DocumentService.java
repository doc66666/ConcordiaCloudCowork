package com.concordia.cloudcowork.core.document.service;

import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentMoveDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentRenameDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import java.util.List;

public interface DocumentService {
    /** 仅供文件上传成功后的内部事务调用；公共 JSON 创建入口不允许创建空 FILE。 */
    DocumentNode createFileNode(Long userId, Long workspaceId, DocumentCreateDto request);
    /** 永久删除节点及后代；版本属于源节点，不是整棵子树的快照版本。 */
    boolean deleteNode(Long userId, Long workspaceId, Long nodeId, Long rowVersion);

    DocumentNode createNode(Long userId, Long workspaceId, DocumentCreateDto documentCreateDto);

    /** parentId 为空查询根目录；只返回一层，按 ID 升序分页。 */
    List<DocumentNode> listChildren(Long userId, Long workspaceId, Long parentId, long afterId, int limit);

    DocumentNode renameNode(Long userId, Long workspaceId, Long nodeId, DocumentRenameDto request);

    DocumentNode moveNode(Long userId, Long workspaceId,
                          Long nodeId, DocumentMoveDto request);
}
