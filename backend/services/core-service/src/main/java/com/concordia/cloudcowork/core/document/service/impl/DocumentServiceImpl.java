package com.concordia.cloudcowork.core.document.service.impl;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentMoveDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentRenameDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.file.exception.FileEditBusyException;
import com.concordia.cloudcowork.core.workspace.service.WorkSpaceService;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

@Service
public class DocumentServiceImpl implements DocumentService {
    private final DocumentMapper documentMapper;
    private final WorkSpaceService workSpaceService;
    private final Clock clock;
    private final int maxDeleteNodes;
    private final ReferenceDataService references;


    public DocumentServiceImpl(DocumentMapper documentMapper,
                               WorkSpaceService workSpaceService,
                               Clock clock,
                               @Value("${app.document.max-delete-nodes:1000}") int maxDeleteNodes,
                               ReferenceDataService references) {
        if (maxDeleteNodes < 1 || maxDeleteNodes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("max-delete-nodes must be between 1 and 2147483646");
        }
        this.documentMapper = documentMapper;
        this.workSpaceService = workSpaceService;
        this.clock = clock;
        this.maxDeleteNodes = maxDeleteNodes;
        this.references = references;
    }

    @Override
    @Transactional
    public boolean deleteNode(Long userId, Long workspaceId, Long nodeId, Long rowVersion) {
        if (workspaceId == null || workspaceId <= 0 || nodeId == null || nodeId <= 0
                || rowVersion == null || rowVersion < 0) {
            throw new InvalidDocumentRequestException("Node IDs must be positive and rowVersion must be nonnegative");
        }
        workSpaceService.requireEditableWorkspace(userId, workspaceId);
        DocumentNode node = documentMapper.findById(workspaceId, nodeId)
                .orElseThrow(DocumentNotFoundException::new);
        if (!node.getRowVersion().equals(rowVersion)) {
            throw new DocumentVersionConflictException();
        }
        // 最多探测上限 + 1 条，而不是为超大树计算完整 COUNT(*)。
        int expected = documentMapper.countSubtreeUpTo(workspaceId, node.getPath(), maxDeleteNodes + 1);
        if (expected > maxDeleteNodes) {
            throw new DocumentDeleteLimitExceededException(maxDeleteNodes);
        }
        if (expected < 1) {
            throw new DocumentVersionConflictException();
        }
        requireNoAgentEditing(workspaceId, node.getPath());
        // SQL 再次检查源版本、路径和规模；整棵子树用一条 DELETE，不分批提交。
        List<Long> affectedIds = documentMapper.findSubtreeIds(workspaceId, node.getPath());
        // 与树删除同事务：包含文件夹下的全部普通文件；对象存储故障不丢清理任务。
        documentMapper.queueFileCleanup(workspaceId, node.getPath());
        int deleted = documentMapper.deleteSubtree(workspaceId, nodeId, node.getPath(), rowVersion, maxDeleteNodes);
        if (deleted != expected) {
            // 包括 0 行或查询后树发生变化的情况；异常让已执行的删除也回滚。
            throw new DocumentVersionConflictException();
        }
        // deleteSubtree 在同一 SQL 中为实际删除的 DOCUMENT 插入 Outbox，失败整体回滚。
        // 正文禁写/连接失效/分批清理由协作服务消费 DOCUMENT_DELETED 后执行。
        references.documentsDeleted(affectedIds);
        return true;
    }

    @Override
    // HTTP 入口由 DocumentController 获取 Redisson 空间树锁，事务结束后释放。
    // 不要把解锁移到本方法 finally：Spring 在方法返回后才提交事务。
    // 创建/移动/重命名/删除共用此锁；其他调用入口也需采用同一锁协议。
    // 空间归档、成员撤权仍需数据库侧协调；现有 PG 行锁不会自动与 Redis 锁互斥。
    // watchdog 不能防止所有失锁场景，唯一约束等数据库保护必须保留。
    @Transactional
    public DocumentNode createNode(Long userId, Long workspaceId, DocumentCreateDto documentCreateDto) {
        if (documentCreateDto != null && documentCreateDto.getType() == DocumentNodeType.FILE) {
            throw new InvalidDocumentRequestException("Use the multipart file upload endpoint");
        }
        return createTreeNode(userId, workspaceId, documentCreateDto);
    }

    @Override
    @Transactional
    public DocumentNode createFileNode(Long userId, Long workspaceId, DocumentCreateDto request) {
        if (request == null || request.getType() != DocumentNodeType.FILE) {
            throw new InvalidDocumentRequestException();
        }
        return createTreeNode(userId, workspaceId, request);
    }

    private DocumentNode createTreeNode(Long userId, Long workspaceId, DocumentCreateDto documentCreateDto) {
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
        references.documentChanged(nodeId);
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
            DocumentNode parent = references.findDocument(workspaceId, parentId)
                    .orElseThrow(DocumentParentNotFoundException::new);
            if (parent.getType() != DocumentNodeType.FOLDER) {
                throw new DocumentParentNotFolderException();
            }
        }
        // 普通分页读不拿结构写锁；多次翻页不是同一个数据库快照。
        return documentMapper.findChildren(workspaceId, parentId, afterId, limit);
    }
    @Override
    @Transactional
    public DocumentNode moveNode(Long userId, Long workspaceId,
                                 Long nodeId, DocumentMoveDto request) {
        if(workspaceId==null||workspaceId<=0||nodeId==null||nodeId<=0
            ||request==null||request.getRowVersion()==null||request.getRowVersion()<0
            ||(request.getTargetParentId()!=null&&request.getTargetParentId()<=0)) {
            throw new InvalidDocumentRequestException("Node IDs must be positive and rowVersion must be nonnegative");
        }
        workSpaceService.requireEditableWorkspace(userId, workspaceId);

        DocumentNode node = documentMapper.findById(workspaceId, nodeId)
                .orElseThrow(DocumentNotFoundException::new);
        if (!node.getRowVersion().equals(request.getRowVersion())) {
            throw new DocumentVersionConflictException();
        }
        DocumentNode targetParent = null;

        if (request.getTargetParentId() != null) {
            targetParent = documentMapper
                    .findById(workspaceId, request.getTargetParentId())
                    .orElseThrow(DocumentParentNotFoundException::new);
        }

        validateMoveTarget(node, targetParent);
        if (Objects.equals(node.getParentId(), request.getTargetParentId())) {
            return node;
        }
        String oldPath = node.getPath();
        String newPath = buildMovedPath(node, targetParent);
        requireNoAgentEditing(workspaceId, oldPath);
        List<Long> affectedIds = documentMapper.findSubtreeIds(workspaceId, oldPath);
        Instant now = clock.instant();
        try {
            int updated = documentMapper.moveNode(
                    workspaceId, nodeId, request.getTargetParentId(),
                    oldPath, newPath, request.getRowVersion(), now);
            if (updated == 0) {
                throw new DocumentVersionConflictException();
            }
            if (updated != 1) {
                throw new IllegalStateException("Expected one moved document node");
            }
            documentMapper.moveDescendants(workspaceId, nodeId, oldPath, newPath, now);
        } catch (RuntimeException e) {
            if (isSiblingNameConflict(e)) {
                throw new DocumentAlreadyExistedException();
            }
            throw e;
        }
        references.documentsChanged(affectedIds);
        return documentMapper
                .findById(workspaceId, nodeId)
                .orElseThrow(() -> new IllegalStateException("Moved document node disappeared inside transaction"));
    }
    @Override
    @Transactional
    public DocumentNode renameNode(Long userId, Long workspaceId, Long nodeId, DocumentRenameDto request) {
        if (workspaceId == null || workspaceId <= 0 || nodeId == null || nodeId <= 0
                || request == null || request.getRowVersion() == null || request.getRowVersion() < 0) {
            throw new InvalidDocumentRequestException("Node IDs must be positive and rowVersion must be nonnegative");
        }
        workSpaceService.requireEditableWorkspace(userId, workspaceId);
        String name = normalizeName(request.getName());
        DocumentNode node = documentMapper.findById(workspaceId, nodeId)
                .orElseThrow(DocumentNotFoundException::new);
        if (!node.getRowVersion().equals(request.getRowVersion())) {
            throw new DocumentVersionConflictException();
        }
        int updated;
        requireNoAgentEditing(workspaceId, node.getPath());
        try {
            // 版本必须在 SQL 中再检查一次；不能只依赖上面的 Java 判断或 Redis 锁。
            updated = documentMapper.renameNode(workspaceId, nodeId, name, request.getRowVersion(), clock.instant());
        } catch (RuntimeException e) {
            // Spring/MyBatis 可能包装原始异常；仅精确匹配 PostgreSQL 同目录名称约束。
            if (isSiblingNameConflict(e)) {
                throw new DocumentAlreadyExistedException();
            }
            throw e;
        }
        if (updated == 0) {
            throw new DocumentVersionConflictException();
        }
        if (updated != 1) {
            throw new IllegalStateException("Expected one renamed document node row, updated " + updated);
        }
        // 从数据库重读更新后的时间和版本，直接返回同一个实体类型。
        references.documentChanged(nodeId);
        return documentMapper.findById(workspaceId, nodeId)
                .orElseThrow(() -> new IllegalStateException("Renamed document node disappeared inside transaction"));
    }

    private void requireNoAgentEditing(Long workspaceId, String path) {
        // 路径覆盖父目录操作：不能删除/移动一个含 Agent 持锁文件的目录绕过文件锁。
        documentMapper.lockSubtreeForFileEdits(workspaceId, path);
        if (documentMapper.hasActiveAgentLeaseInSubtree(workspaceId, path)) throw new FileEditBusyException();
    }

    /**
     * 只判断移动目标是否合法，不查询、不写库、不加锁。
     * node 是待移动节点；targetParent 是查出的同空间目标父节点。
     * targetParent == null 仅表示请求移动到空间根目录；查询不到目标应由调用方抛 404。
     * 调用方负责先校验权限、节点存在性和版本，并在持有空间树锁的事务内查询这两个节点。
     */
    private void validateMoveTarget(DocumentNode node, DocumentNode targetParent) {
        // 目标为空时允许移动到空间根目录。
        if(targetParent==null){return;}
        // 目标必须为 FOLDER。
        if(targetParent.getType() != DocumentNodeType.FOLDER){throw  new DocumentParentNotFolderException();}
        // 目标是自身或后代时禁止移动。
        String nodePath= node.getPath();
        String targetParentPath= targetParent.getPath();
        List<String> nodePathList = Arrays.stream(nodePath.split("\\.")).toList();
        List<String> targetPathList = Arrays.stream(targetParentPath.split("\\.")).toList();
        // 目标层级更浅，不可能是节点自身，也不可能是它的后代。
        if (targetPathList.size() < nodePathList.size()) {
            return;
        }
        for(int i=0;i<nodePathList.size();i++){
            if(!targetPathList.get(i).equals(nodePathList.get(i))){
                return;
            }
        }
        // 判断后代须匹配完整路径段边界：w7.n10.n20 是 w7.n10 的后代，w7.n100 不是。
        throw new DocumentMoveInvalidTargetException();
    }
    private String buildMovedPath(DocumentNode node, DocumentNode targetParent) {
        // 调用方先执行 validateMoveTarget；这里仅计算路径。
        String parentPath = targetParent == null
                ? "w" + node.getWorkspaceId()
                : targetParent.getPath();

        return parentPath + ".n" + node.getId();
    }
    private boolean isSiblingNameConflict(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof PSQLException sql && "23505".equals(sql.getSQLState())
                    && sql.getServerErrorMessage() != null
                    && "uk_document_node_sibling_name".equals(sql.getServerErrorMessage().getConstraint())) {
                return true;
            }
        }
        return false;
    }

    private String validateAndNormalize(DocumentCreateDto request) {
        if (request == null || request.getType() == null
                || (request.getParentId() != null && request.getParentId() <= 0)) {
            throw new InvalidDocumentRequestException();
        }
        return normalizeName(request.getName());
    }

    private String normalizeName(String rawName) {
        if (rawName == null || rawName.length() > 255) {
            throw new InvalidDocumentRequestException();
        }
        String name = rawName.strip();
        if (name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new InvalidDocumentRequestException();
        }
        return name;
    }
}
