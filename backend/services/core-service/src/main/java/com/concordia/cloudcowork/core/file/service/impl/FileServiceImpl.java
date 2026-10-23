package com.concordia.cloudcowork.core.file.service.impl;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.model.value.RedisPrefix;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.file.mapper.FileMapper;
import com.concordia.cloudcowork.core.file.model.entity.FileObject;
import com.concordia.cloudcowork.core.file.service.FileService;
import com.concordia.cloudcowork.core.file.storage.*;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceForbiddenException;
import com.concordia.cloudcowork.core.workspace.exception.WorkspaceNotFoundException;
import com.concordia.cloudcowork.core.workspace.mapper.WorkspaceMapper;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Service
public class FileServiceImpl implements FileService {
    public static final long MAX_BYTES=10L*1024*1024;
    private static final Logger log=LoggerFactory.getLogger(FileServiceImpl.class);
    private final FileMapper files;
    private final DocumentMapper nodes;
    private final DocumentService documents;
    private final WorkspaceMapper workspaces;
    private final S3FileStorage storage;
    private final RedissonClient redis;
    private final TransactionTemplate transaction;
    private final long lockWaitMs;

    public FileServiceImpl(FileMapper files,DocumentMapper nodes,DocumentService documents,
            WorkspaceMapper workspaces,S3FileStorage storage,RedissonClient redis,
            PlatformTransactionManager manager,@Value("${app.redis-lock.wait-time-ms:1000}") long lockWaitMs) {
        this.files=files; this.nodes=nodes; this.documents=documents; this.workspaces=workspaces;
        this.storage=storage; this.redis=redis; this.transaction=new TransactionTemplate(manager); this.lockWaitMs=lockWaitMs;
    }

    @Override
    public DocumentNode upload(long userId,long workspaceId,Long parentId,MultipartFile file) {
        requireAccess(userId,workspaceId,true);
        if(file==null || file.getOriginalFilename()==null) throw new InvalidDocumentRequestException("A file is required");
        if(file.getSize()>MAX_BYTES) throw new MaxUploadSizeExceededException(MAX_BYTES);
        String name=file.getOriginalFilename().strip();
        if(name.isEmpty() || name.length()>255 || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl))
            throw new InvalidDocumentRequestException("Invalid file name");
        requireParent(workspaceId,parentId);
        String key=ObjectKeys.file(workspaceId);
        // 先持久化回收记录，再访问外部存储。进程崩溃/PUT 响应丢失仍能回收孤儿对象。
        files.stage(key);
        try(var input=file.getInputStream()) { storage.put(key,input,file.getSize()); }
        catch(IOException e) { throw new FileStorageException(e); }

        // 慢上传不占树锁、不占数据库事务。完成时重新验权及校验父节点。
        RLock lock=acquire(workspaceId);
        try {
            return transaction.execute(status->{
                requireAccess(userId,workspaceId,true);
                if(files.complete(key)!=1) throw new FileStorageException("Upload expired; retry with a new upload");
                DocumentNode node=documents.createFileNode(userId,workspaceId,
                        new DocumentCreateDto(parentId,name,DocumentNodeType.FILE));
                FileObject metadata=new FileObject();
                metadata.setNodeId(node.getId()); metadata.setObjectKey(key); metadata.setSizeBytes(file.getSize());
                if(files.insert(metadata)!=1) throw new IllegalStateException("File metadata insert failed");
                return node;
            });
        } finally {
            try { lock.unlock(); }
            catch(IllegalMonitorStateException | RedisException e) { log.error("File tree lock release failed for workspace {}",workspaceId,e); }
        }
        // 不在 catch 中直接删对象：提交回执丢失不代表事务没提交。回收表是唯一删除依据。
    }

    @Override
    public Resource download(long userId,long workspaceId,long nodeId) {
        requireAccess(userId,workspaceId,false);
        FileObject file=files.find(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
        var input=storage.open(file.getObjectKey());
        // 不把 bytes 放入 byte[]，Resource 转换器流式写响应并关闭输入流。
        return new InputStreamResource(input) {
            @Override public String getFilename() { return file.getName(); }
            @Override public long contentLength() { return file.getSizeBytes(); }
        };
    }

    private void requireAccess(long userId,long workspaceId,boolean edit) {
        // 文件下载不是编辑热路径；当前用户/成员/空间在一条 SQL 中确认，不签发脱离撤权的直链。
        var workspace=workspaces.findVisibleById(workspaceId,userId).orElseThrow(WorkspaceNotFoundException::new);
        if(edit && !Set.of("OWNER","ADMIN","EDITOR").contains(workspace.getCurrentUserRole()))
            throw new WorkspaceForbiddenException();
    }
    private void requireParent(long workspaceId,Long parentId) {
        if(parentId==null) return;
        if(parentId<=0) throw new InvalidDocumentRequestException();
        var parent=nodes.findById(workspaceId,parentId).orElseThrow(DocumentParentNotFoundException::new);
        if(parent.getType()!=DocumentNodeType.FOLDER) throw new DocumentParentNotFolderException();
    }
    private RLock acquire(long workspaceId) {
        try {
            RLock lock=redis.getLock(RedisPrefix.workspaceTreeLock(workspaceId));
            if(!lock.tryLock(lockWaitMs,TimeUnit.MILLISECONDS)) throw new DocumentTreeBusyException();
            return lock;
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt(); throw new DocumentLockUnavailableException(e);
        } catch(RedisException e) { throw new DocumentLockUnavailableException(e); }
    }
}
