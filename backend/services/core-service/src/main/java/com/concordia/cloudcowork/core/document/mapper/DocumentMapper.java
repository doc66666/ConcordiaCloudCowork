package com.concordia.cloudcowork.core.document.mapper;

import com.concordia.cloudcowork.core.document.model.entity.DocumentNode;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.Optional;
import java.util.List;

@Mapper
public interface DocumentMapper {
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
