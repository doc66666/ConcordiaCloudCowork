package com.concordia.cloudcowork.core.file.service.impl;

import com.concordia.cloudcowork.core.document.exception.*;
import com.concordia.cloudcowork.core.document.mapper.DocumentMapper;
import com.concordia.cloudcowork.core.document.model.dto.DocumentCreateDto;
import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.enums.DocumentNodeType;
import com.concordia.cloudcowork.core.document.model.value.RedisPrefix;
import com.concordia.cloudcowork.core.document.service.DocumentService;
import com.concordia.cloudcowork.core.file.mapper.FileMapper;
import com.concordia.cloudcowork.core.file.mapper.FileEditLeaseMapper;
import com.concordia.cloudcowork.core.file.exception.FileEditLeaseLostException;
import com.concordia.cloudcowork.core.file.model.entity.FileObject;
import com.concordia.cloudcowork.core.file.service.FileService;
import com.concordia.cloudcowork.core.shared.cache.ReferenceDataService;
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
import java.util.UUID;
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
    private final ReferenceDataService references;
    private final FileEditLeaseMapper leases;

    public FileServiceImpl(FileMapper files,DocumentMapper nodes,DocumentService documents,
            WorkspaceMapper workspaces,S3FileStorage storage,RedissonClient redis,
            PlatformTransactionManager manager,@Value("${app.redis-lock.wait-time-ms:1000}") long lockWaitMs,
            ReferenceDataService references,FileEditLeaseMapper leases) {
        this.files=files; this.nodes=nodes; this.documents=documents; this.workspaces=workspaces;
        this.storage=storage; this.redis=redis; this.transaction=new TransactionTemplate(manager); this.lockWaitMs=lockWaitMs;
        this.references=references;
        this.leases=leases;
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
        return download(userId,workspaceId,nodeId,null);
    }

    @Override
    public Resource download(long userId,long workspaceId,long nodeId,Long rowVersion) {
        return download(userId,workspaceId,nodeId,rowVersion,null);
    }

    @Override
    public Resource download(long userId,long workspaceId,long nodeId,Long rowVersion,Long maxBytes) {
        if(maxBytes!=null && (maxBytes<1 || maxBytes>MAX_BYTES)) throw new InvalidDocumentRequestException();
        requireAccess(userId,workspaceId,false);
        FileObject file=files.find(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
        // 元数据与对象key来自同一查询，编辑器不会将新字节误配到旧版本上。
        if(rowVersion!=null && !rowVersion.equals(file.getRowVersion())) throw new DocumentVersionConflictException();
        // Reject before opening S3 or transferring bytes; read tools need only small documents.
        if(maxBytes!=null && file.getSizeBytes()>maxBytes)
            throw new com.concordia.cloudcowork.core.file.exception.FileReadTooLargeException();
        var input=storage.open(file.getObjectKey());
        // 不把 bytes 放入 byte[]，Resource 转换器流式写响应并关闭输入流。
        return new InputStreamResource(input) {
            @Override public String getFilename() { return file.getName(); }
            @Override public long contentLength() { return file.getSizeBytes(); }
        };
    }

    @Override
    public DocumentNode metadata(long userId,long workspaceId,long nodeId) {
        requireAccess(userId,workspaceId,false);
        var node=nodes.findById(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
        if(node.getType()!=DocumentNodeType.FILE) throw new DocumentNotFoundException();
        return node;
    }

    @Override
    public DocumentNode replace(long userId,long workspaceId,long nodeId,long rowVersion,UUID leaseToken,MultipartFile file) {
        requireAccess(userId,workspaceId,true);
        if(rowVersion<0 || file==null) throw new InvalidDocumentRequestException();
        if(leaseToken==null) throw new FileEditLeaseLostException();
        if(file.getSize()>MAX_BYTES) throw new MaxUploadSizeExceededException(MAX_BYTES);
        var before=metadata(userId,workspaceId,nodeId);
        if(!before.getRowVersion().equals(rowVersion)) throw new DocumentVersionConflictException();
        if(!leases.isValid(nodeId,userId,leaseToken.toString())) throw new FileEditLeaseLostException();
        String key=ObjectKeys.file(workspaceId);
        files.stage(key);
        try(var input=file.getInputStream()) { storage.put(key,input,file.getSize()); }
        catch(IOException e) { throw new FileStorageException(e); }
        RLock lock=acquire(workspaceId);
        try {
            return transaction.execute(status->{
                // The same PG row serializes lease acquisition/release and publication. Slow S3 I/O
                // happened outside this transaction; a token may have expired or been replaced meanwhile.
                leases.lockNode(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
                requireAccess(userId,workspaceId,true);
                if(!leases.isValid(nodeId,userId,leaseToken.toString())) throw new FileEditLeaseLostException();
                // Check the database clock again at the final CAS, not a browser/JVM expiry estimate.
                if(files.advanceVersion(workspaceId,nodeId,rowVersion,userId,leaseToken.toString())!=1) {
                    if(!leases.isValid(nodeId,userId,leaseToken.toString())) throw new FileEditLeaseLostException();
                    throw new DocumentVersionConflictException();
                }
                var old=files.find(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
                if(files.complete(key)!=1) throw new FileStorageException("Upload expired; retry");
                if(files.replace(nodeId,key,file.getSize())!=1) throw new IllegalStateException("File replacement failed");
                files.retire(old.getObjectKey());
                references.documentChanged(nodeId);
                return nodes.findById(workspaceId,nodeId).orElseThrow(DocumentNotFoundException::new);
            });
        } finally {
            try { lock.unlock(); }
            catch(IllegalMonitorStateException | RedisException e) { log.error("File save lock release failed for workspace {}",workspaceId,e); }
        }
        // 提交结果不明确时仍由持久回收表裁决，禁止在catch直接删除新对象。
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
