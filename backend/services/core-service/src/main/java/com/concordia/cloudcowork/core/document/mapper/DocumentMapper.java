package com.concordia.cloudcowork.core.document.mapper;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import com.concordia.cloudcowork.core.document.model.dto.WsTicketDataDto;
import com.concordia.cloudcowork.core.document.model.dto.DocumentAccessDto;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Options;

import java.time.Instant;
import java.util.Optional;
import java.util.List;

@Mapper
public interface DocumentMapper {
    @Select("""
            <script>
            SELECT id, workspace_id, parent_id, name, type, path::text AS path,
                   created_by, created_at, updated_at, row_version
            FROM core.document_node WHERE workspace_id=#{workspaceId} AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id
            </script>
            """)
    List<DocumentNode> findReadNodes(@Param("workspaceId") long workspaceId, @Param("ids") List<Long> ids);

    @Select("""
            SELECT id, workspace_id, parent_id, name, type, path::text AS path,
                   created_by, created_at, updated_at, row_version
            FROM core.document_node
            WHERE workspace_id=#{workspaceId} AND id>#{afterId}
              AND path <@ CAST(#{rootPath} AS public.ltree) AND id!=#{rootId}
              AND (#{query}='' OR position(lower(#{query}) in lower(name))>0)
            ORDER BY id LIMIT #{limit}
            """)
    List<DocumentNode> findReadTree(@Param("workspaceId") long workspaceId, @Param("rootPath") String rootPath,
            @Param("rootId") long rootId, @Param("query") String query, @Param("afterId") long afterId, @Param("limit") int limit);
    // 与 FILE 租约申请、续约、保存共用节点行锁。必须在同一事务内先锁再检查租约。
    @Select("""
            SELECT id FROM core.document_node
            WHERE workspace_id=#{workspaceId} AND path <@ CAST(#{path} AS public.ltree)
            ORDER BY id FOR UPDATE
            """)
    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    List<Long> lockSubtreeForFileEdits(@Param("workspaceId") Long workspaceId, @Param("path") String path);

    @Select("""
            SELECT EXISTS (
              SELECT 1 FROM core.file_edit_lease l JOIN core.document_node n ON n.id=l.node_id
              WHERE n.workspace_id=#{workspaceId} AND n.path <@ CAST(#{path} AS public.ltree)
                AND l.mode='AGENT' AND l.expires_at>clock_timestamp()
            )
            """)
    @Options(useCache=false, flushCache=Options.FlushCachePolicy.TRUE)
    boolean hasActiveAgentLeaseInSubtree(@Param("workspaceId") Long workspaceId, @Param("path") String path);

    @Insert("""
            INSERT INTO core.file_cleanup (object_key, available_at)
            SELECT f.object_key, now() FROM core.file_object f
            JOIN core.document_node n ON n.id=f.node_id
            WHERE n.workspace_id=#{workspaceId} AND n.path <@ CAST(#{path} AS public.ltree)
            ON CONFLICT (object_key) DO NOTHING
            """)
    int queueFileCleanup(@Param("workspaceId") Long workspaceId, @Param("path") String path);

    @Select("""
            SELECT id, workspace_id, parent_id, name, type, path::text AS path,
                   created_by, created_at, updated_at, row_version
            FROM core.document_node WHERE id = #{nodeId}
            """)
    Optional<DocumentNode> findByNodeId(@Param("nodeId") Long nodeId);

    @Select("""
            <script>
            SELECT id, workspace_id, parent_id, name, type, path::text AS path,
                   created_by, created_at, updated_at, row_version
            FROM core.document_node WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<DocumentNode> findByNodeIds(@Param("ids") List<Long> ids);

    // 树锁内收集全部受影响 ID，提交后同步子节点缓存（含当时尚未缓存的并发加载）。
    @Select("""
            SELECT id FROM core.document_node
            WHERE workspace_id = #{workspaceId} AND path <@ CAST(#{path} AS public.ltree)
            """)
    List<Long> findSubtreeIds(@Param("workspaceId") Long workspaceId, @Param("path") String path);
    @Select("""
            SELECT d.id AS document_id, d.workspace_id, m.role, w.permission_version
            FROM core.document_node d
            JOIN core.workspace w ON w.id = d.workspace_id
            JOIN core.workspace_member m ON m.workspace_id = w.id
            JOIN core.app_user u ON u.id = m.user_id
            WHERE d.id = #{documentId} AND d.workspace_id = #{workspaceId}
              AND m.user_id = #{userId} AND d.type = 'DOCUMENT'
              AND w.status = 'ACTIVE' AND m.status = 'ACTIVE' AND u.status = 'ACTIVE'
              AND m.role IN ('OWNER', 'ADMIN', 'EDITOR', 'VIEWER')
            """)
    Optional<DocumentAccessDto> findReadableDocumentAccess(@Param("userId") Long userId,
            @Param("workspaceId") Long workspaceId, @Param("documentId") Long documentId);

    @Select("""
            SELECT d.id AS document_id, d.workspace_id, d.type AS node_type,
                   m.user_id, m.role, w.permission_version
            FROM core.document_node d
            JOIN core.workspace w ON w.id = d.workspace_id
            JOIN core.workspace_member m ON m.workspace_id = w.id
            JOIN core.app_user u ON u.id = m.user_id
            WHERE d.id = #{documentId} AND m.user_id = #{userId}
              AND w.status = 'ACTIVE' AND m.status = 'ACTIVE' AND u.status = 'ACTIVE'
              AND m.role IN ('OWNER', 'ADMIN', 'EDITOR', 'VIEWER')
            """)
    Optional<WsTicketDataDto> findReadableTicketData(
            @Param("userId") Long userId, @Param("documentId") Long documentId);

    @Select("""
            SELECT count(*) FROM (
                SELECT id FROM core.document_node
                WHERE workspace_id = #{workspaceId} AND path <@ CAST(#{path} AS public.ltree)
                LIMIT #{scanLimit}
            ) AS bounded_subtree
            """)
    int countSubtreeUpTo(@Param("workspaceId") Long workspaceId, @Param("path") String path,
                         @Param("scanLimit") int scanLimit);

    // DELETE RETURNING 的实际删除结果直接形成 Outbox，避免先查 ID 后逐条插入。
    @Select(value = """
            WITH source AS MATERIALIZED (
                SELECT id FROM core.document_node
                WHERE workspace_id = #{workspaceId} AND id = #{nodeId}
                  AND row_version = #{rowVersion} AND path = CAST(#{path} AS public.ltree)
                FOR UPDATE
            ), targets AS MATERIALIZED (
                SELECT id FROM core.document_node
                WHERE workspace_id = #{workspaceId} AND path <@ CAST(#{path} AS public.ltree)
                LIMIT (#{maxNodes} + 1)
            ), deleted AS (
            DELETE FROM core.document_node AS node USING targets
            WHERE node.workspace_id = #{workspaceId} AND node.id = targets.id
              AND node.path <@ CAST(#{path} AS public.ltree)
              AND EXISTS (SELECT 1 FROM source)
              AND (SELECT count(*) FROM targets) <= #{maxNodes}
            RETURNING node.id, node.workspace_id, node.type
            ), events AS (
                INSERT INTO core.permission_event_outbox
                    (event_id,event_type,workspace_id,document_id,created_at,next_attempt_at)
                SELECT gen_random_uuid(),'DOCUMENT_DELETED',workspace_id,id,now(),now()
                FROM deleted WHERE type='DOCUMENT'
                RETURNING event_id
            )
            SELECT count(*)::integer FROM deleted
            """, affectData = true)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    int deleteSubtree(@Param("workspaceId") Long workspaceId, @Param("nodeId") Long nodeId,
                      @Param("path") String path, @Param("rowVersion") Long rowVersion,
                      @Param("maxNodes") int maxNodes);

    @Select("SELECT nextval(pg_get_serial_sequence('core.document_node', 'id'))")
    Long nextId();
    @Update("""
        UPDATE core.document_node
        SET parent_id = #{targetParentId,jdbcType=BIGINT},
            path = CAST(#{newPath} AS public.ltree),
            updated_at = #{updatedAt},
            row_version = row_version + 1
        WHERE workspace_id = #{workspaceId}
          AND id = #{nodeId}
          AND row_version = #{rowVersion}
          AND path = CAST(#{oldPath} AS public.ltree)
        """)
    int moveNode(@Param("workspaceId") Long workspaceId,
                 @Param("nodeId") Long nodeId,
                 @Param("targetParentId") Long targetParentId,
                 @Param("oldPath") String oldPath,
                 @Param("newPath") String newPath,
                 @Param("rowVersion") Long rowVersion,
                 @Param("updatedAt") Instant updatedAt);
    @Update("""
        UPDATE core.document_node
        SET path = CAST(#{newPath} AS public.ltree)
                   || public.subpath(
                       path,
                       public.nlevel(CAST(#{oldPath} AS public.ltree))
                   ),
            updated_at = #{updatedAt},
            row_version = row_version + 1
        WHERE workspace_id = #{workspaceId}
          AND path <@ CAST(#{oldPath} AS public.ltree)
          AND id <> #{nodeId}
        """)
    int moveDescendants(@Param("workspaceId") Long workspaceId,
                        @Param("nodeId") Long nodeId,
                        @Param("oldPath") String oldPath,
                        @Param("newPath") String newPath,
                        @Param("updatedAt") Instant updatedAt);
    @Select("""
            SELECT id, workspace_id, parent_id, name, type, path::text AS path,
                   created_by, created_at, updated_at, row_version
            FROM core.document_node
            WHERE workspace_id = #{workspaceId} AND id = #{nodeId}
            """)
    Optional<DocumentNode> findById(@Param("workspaceId") Long workspaceId, @Param("nodeId") Long nodeId);

    @Select("""
            <script>
            SELECT id, workspace_id, parent_id, name, type, path::text AS path,
                   created_by, created_at, updated_at, row_version
            FROM core.document_node
            WHERE workspace_id = #{workspaceId}
            <choose>
                <when test="parentId != null">AND parent_id = #{parentId}</when>
                <otherwise>AND parent_id IS NULL</otherwise>
            </choose>
              AND id &gt; #{afterId}
            ORDER BY id ASC
            LIMIT #{limit}
            </script>
            """)
    List<DocumentNode> findChildren(@Param("workspaceId") Long workspaceId,
                                    @Param("parentId") Long parentId,
                                    @Param("afterId") long afterId,
                                    @Param("limit") int limit);

    @Insert("""
            INSERT INTO core.document_node (
                id, workspace_id, parent_id, name, type, path,
                created_by, updated_at, created_at, row_version
            ) VALUES (
                #{id}, #{workspaceId}, #{parentId}, #{name}, #{type}, CAST(#{path} AS public.ltree),
                #{createdBy}, #{updatedAt}, #{createdAt}, #{rowVersion}
            )
            ON CONFLICT ON CONSTRAINT uk_document_node_sibling_name DO NOTHING
            """)
    // 只有同目录重名才返回 0；其他数据库错误仍然抛出，交给全局处理器。
    int createNode(DocumentNode documentNode);

    @Update("""
            UPDATE core.document_node
            SET name = #{name}, updated_at = #{updatedAt}, row_version = row_version + 1
            WHERE workspace_id = #{workspaceId} AND id = #{nodeId} AND row_version = #{rowVersion}
            """)
    int renameNode(@Param("workspaceId") Long workspaceId, @Param("nodeId") Long nodeId,
                   @Param("name") String name, @Param("rowVersion") Long rowVersion,
                   @Param("updatedAt") Instant updatedAt);
}
