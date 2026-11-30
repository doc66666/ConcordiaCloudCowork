package com.concordia.cloudcowork.core.file.mapper;

import com.concordia.cloudcowork.core.file.model.entity.FileObject;
import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.Optional;

@Mapper
public interface FileMapper {
    @Insert("INSERT INTO core.file_cleanup(object_key,available_at) VALUES(#{key},now()+interval '1 hour')")
    int stage(String key);

    // 与目录/文件元数据 INSERT 同事务。回收已领取或超时的上传不能再次发布。
    @Delete("DELETE FROM core.file_cleanup WHERE object_key=#{key} AND NOT claimed AND available_at>now()")
    int complete(String key);

    @Insert("INSERT INTO core.file_object(node_id,object_key,size_bytes) VALUES(#{nodeId},#{objectKey},#{sizeBytes})")
    int insert(FileObject file);

    @Select("""
        SELECT f.node_id,f.object_key,f.size_bytes,f.created_at,n.name,n.row_version
        FROM core.file_object f JOIN core.document_node n ON n.id=f.node_id
        WHERE n.workspace_id=#{workspaceId} AND n.id=#{nodeId} AND n.type='FILE'
        """)
    Optional<FileObject> find(@Param("workspaceId") long workspaceId, @Param("nodeId") long nodeId);

    @Update("""
        UPDATE core.document_node SET row_version=row_version+1,updated_at=now()
        WHERE workspace_id=#{workspaceId} AND id=#{nodeId} AND type='FILE' AND row_version=#{version}
          AND EXISTS(SELECT 1 FROM core.file_edit_lease l WHERE l.node_id=#{nodeId} AND l.user_id=#{userId}
            AND l.token=CAST(#{leaseToken} AS uuid) AND l.expires_at>clock_timestamp())
        """)
    int advanceVersion(@Param("workspaceId") long workspaceId,@Param("nodeId") long nodeId,@Param("version") long version,
            @Param("userId") long userId,@Param("leaseToken") String leaseToken);

    @Update("UPDATE core.file_object SET object_key=#{key},size_bytes=#{size} WHERE node_id=#{nodeId}")
    int replace(@Param("nodeId") long nodeId,@Param("key") String key,@Param("size") long size);

    // 延迟回收，给已经开始读取旧版本的请求留出时间；与元数据替换同事务。
    @Insert("INSERT INTO core.file_cleanup(object_key,available_at) VALUES(#{key},now()+interval '1 hour') ON CONFLICT DO NOTHING")
    int retire(String key);

    @Select(value="""
        WITH candidates AS (
          SELECT object_key FROM core.file_cleanup WHERE available_at<=now()
          ORDER BY available_at LIMIT 4 FOR UPDATE SKIP LOCKED
        )
        UPDATE core.file_cleanup q SET claimed=true,attempts=attempts+1,
          available_at=now()+interval '2 minutes'
        FROM candidates c WHERE q.object_key=c.object_key RETURNING q.object_key
        """, affectData=true)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    List<String> claimCleanup();

    @Delete("DELETE FROM core.file_cleanup WHERE object_key=#{key} AND claimed")
    int cleanupDone(String key);

    @Update("UPDATE core.file_cleanup SET last_error=#{error} WHERE object_key=#{key} AND claimed")
    int cleanupFailed(@Param("key") String key,@Param("error") String error);
}
