package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.exception.DocumentAlreadyExistedException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFoundException;
import com.concordia.cloudcowork.core.document.exception.DocumentParentNotFolderException;
import com.concordia.cloudcowork.core.document.exception.InvalidDocumentRequestException;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

@Service
public class DocumentServiceImpl implements DocumentService {
    private final DocumentMapper documentMapper;
    private final WorkSpaceService workSpaceService;
    private final Clock clock;


    public DocumentServiceImpl(DocumentMapper documentMapper,
                               WorkSpaceService workSpaceService,
                               Clock clock) {
        this.documentMapper = documentMapper;
        this.workSpaceService = workSpaceService;
        this.clock = clock;
    }

    @Override
    // HTTP 入口由 DocumentController 获取 Redisson 空间树锁，事务结束后释放。
    // 不要把解锁移到本方法 finally：Spring 在方法返回后才提交事务。
    // TODO(concurrency): 将来的移动/删除及其它调用入口需采用同一锁协议。
    // 空间归档、成员撤权仍需数据库侧协调；现有 PG 行锁不会自动与 Redis 锁互斥。
    // watchdog 不能防止所有失锁场景，唯一约束等数据库保护必须保留。
    @Transactional
    public DocumentNode createNode(Long userId, Long workspaceId, DocumentCreateDto documentCreateDto) {
        // 先检查权限，不访问或泄露无权空间里的父节点信息。
        workSpaceService.requireEditableWorkspace(userId, workspaceId);
        String name = validateAndNormalize(documentCreateDto);

        DocumentNode parent = null;
        if (documentCreateDto.getParentId() != null) {
            parent = documentMapper.findById(workspaceId, documentCreateDto.getParentId())
                    .orElseThrow(DocumentParentNotFoundException::new);
            if (parent.getType() != DocumentNodeType.FOLDER) {
                throw new DocumentParentNotFolderException();
            }
        }

        // 必须先取 ID 再生成 path；不能等 INSERT 后才用 generatedKeys 获取 ID。
        Long nodeId = documentMapper.nextId();
        if (nodeId == null || nodeId <= 0) {
            throw new IllegalStateException("Database did not return a valid node ID");
        }
        String parentPath = parent == null ? "w" + workspaceId : parent.getPath();
        String path = parentPath + ".n" + nodeId;

        Instant now = clock.instant();
        DocumentNode documentNode = new DocumentNode();
        documentNode.setId(nodeId);
        documentNode.setCreatedBy(userId);
        documentNode.setCreatedAt(now);
        documentNode.setName(name);
        documentNode.setUpdatedAt(now);
        documentNode.setParentId(documentCreateDto.getParentId());
        documentNode.setRowVersion(0L);
        documentNode.setWorkspaceId(workspaceId);
        documentNode.setType(documentCreateDto.getType());
        documentNode.setPath(path);
        int inserted = documentMapper.createNode(documentNode);
        if (inserted == 0) {
            throw new DocumentAlreadyExistedException();
        }
        if (inserted != 1) {
            throw new IllegalStateException("Expected one document node row, inserted " + inserted);
        }
        return documentNode;
    }

    @Override
    @Transactional(readOnly = true)
    public List<DocumentNode> listChildren(Long userId, Long workspaceId, Long parentId, long afterId, int limit) {
        if (workspaceId == null || workspaceId <= 0 || (parentId != null && parentId <= 0)
                || afterId < 0 || limit < 1 || limit > 100) {
            throw new InvalidDocumentRequestException("workspaceId/parentId must be positive; afterId >= 0; limit must be 1..100");
        }
        // 查看不要求编辑权限：ACTIVE 的 VIEWER 也可读。先验权，再查询父节点。
        workSpaceService.getWorkspace(userId, workspaceId);
        if (parentId != null) {
            DocumentNode parent = documentMapper.findById(workspaceId, parentId)
                    .orElseThrow(DocumentParentNotFoundException::new);
            if (parent.getType() != DocumentNodeType.FOLDER) {
                throw new DocumentParentNotFolderException();
            }
        }
        // 普通分页读不拿结构写锁；多次翻页不是同一个数据库快照。
        return documentMapper.findChildren(workspaceId, parentId, afterId, limit);
    }

    private String validateAndNormalize(DocumentCreateDto request) {
        if (request == null || request.getName() == null || request.getName().length() > 255
                || request.getType() == null || (request.getParentId() != null && request.getParentId() <= 0)) {
            throw new InvalidDocumentRequestException();
        }
        String name = request.getName().strip();
        if (name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new InvalidDocumentRequestException();
        }
        return name;
    }
}
