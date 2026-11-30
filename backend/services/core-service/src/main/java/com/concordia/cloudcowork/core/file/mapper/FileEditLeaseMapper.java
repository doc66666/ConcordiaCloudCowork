package com.concordia.cloudcowork.core.file.mapper;

import com.concordia.cloudcowork.core.file.model.entity.FileEditLease;
import org.apache.ibatis.annotations.*;
import java.util.Optional;

@Mapper
public interface FileEditLeaseMapper {
    // The common serialization point for acquiring a permit and publishing content.
    @Select("SELECT id FROM core.document_node WHERE workspace_id=#{workspaceId} AND id=#{nodeId} AND type='FILE' FOR UPDATE")
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Optional<Long> lockNode(@Param("workspaceId") long workspaceId, @Param("nodeId") long nodeId);

    @Delete("DELETE FROM core.file_edit_lease WHERE node_id=#{nodeId} AND expires_at<=clock_timestamp()")
    int deleteExpired(long nodeId);

    @Select("""
        SELECT token::text,node_id,user_id,client_id::text,mode,expires_at FROM core.file_edit_lease
        WHERE node_id=#{nodeId} AND user_id=#{userId} AND client_id=CAST(#{clientId} AS uuid)
          AND mode=#{mode} AND expires_at>clock_timestamp()
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Optional<FileEditLease> findClient(@Param("nodeId") long nodeId,@Param("userId") long userId,
            @Param("clientId") String clientId,@Param("mode") String mode);

    @Select("""
        SELECT EXISTS(SELECT 1 FROM core.file_edit_lease WHERE node_id=#{nodeId}
          AND expires_at>clock_timestamp() AND (#{mode}='AGENT' OR mode='AGENT'))
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    boolean conflicts(@Param("nodeId") long nodeId,@Param("mode") String mode);

    @Select(value="""
        INSERT INTO core.file_edit_lease(token,node_id,user_id,client_id,mode,expires_at)
        VALUES(CAST(#{token} AS uuid),#{nodeId},#{userId},CAST(#{clientId} AS uuid),#{mode},
               clock_timestamp()+make_interval(secs => #{seconds}))
        RETURNING token::text,node_id,user_id,client_id::text,mode,expires_at
        """,affectData=true)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    FileEditLease insert(@Param("token") String token,@Param("nodeId") long nodeId,@Param("userId") long userId,
            @Param("clientId") String clientId,@Param("mode") String mode,@Param("seconds") int seconds);

    @Select(value="""
        UPDATE core.file_edit_lease SET expires_at=clock_timestamp()+make_interval(secs => #{seconds})
        WHERE node_id=#{nodeId} AND user_id=#{userId} AND token=CAST(#{token} AS uuid)
          AND expires_at>clock_timestamp()
        RETURNING token::text,node_id,user_id,client_id::text,mode,expires_at
        """,affectData=true)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    Optional<FileEditLease> renew(@Param("nodeId") long nodeId,@Param("userId") long userId,
            @Param("token") String token,@Param("seconds") int seconds);

    @Delete("DELETE FROM core.file_edit_lease WHERE node_id=#{nodeId} AND user_id=#{userId} AND token=CAST(#{token} AS uuid)")
    int release(@Param("nodeId") long nodeId,@Param("userId") long userId,@Param("token") String token);

    @Select("""
        SELECT EXISTS(SELECT 1 FROM core.file_edit_lease WHERE node_id=#{nodeId} AND user_id=#{userId}
          AND token=CAST(#{token} AS uuid) AND expires_at>clock_timestamp())
        """)
    @Options(useCache=false,flushCache=Options.FlushCachePolicy.TRUE)
    boolean isValid(@Param("nodeId") long nodeId,@Param("userId") long userId,@Param("token") String token);

}
