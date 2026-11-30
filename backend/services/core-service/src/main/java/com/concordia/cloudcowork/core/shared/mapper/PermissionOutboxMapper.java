package com.concordia.cloudcowork.core.shared.mapper;

import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import org.apache.ibatis.annotations.*;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.ObjectTypeHandler;

import java.util.List;
import java.util.UUID;

@Mapper
public interface PermissionOutboxMapper {
    /** Must participate in the business transaction; never enqueue in afterCommit. */
    @Insert("""
            INSERT INTO core.permission_event_outbox (
                event_id, event_type, workspace_id, document_id, user_id, workspace_permission_version, session_id,
                created_at, next_attempt_at
            ) VALUES (
                #{eventId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
                #{eventType}, #{workspaceId}, #{documentId,jdbcType=BIGINT}, #{userId,jdbcType=BIGINT}, #{workspacePermissionVersion,jdbcType=BIGINT},
                CAST(#{sessionId,jdbcType=VARCHAR} AS uuid), #{createdAt}, #{createdAt}
            )
            """)
    int insert(PermissionOutboxEvent event);

    @Select("""
            SELECT event_id, event_type, workspace_id, document_id, user_id, workspace_permission_version, session_id,
                   created_at, status, published_at, attempts, next_attempt_at, claim_token, locked_until
            FROM core.permission_event_outbox
            WHERE event_id = #{eventId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
            """)
    @Results(id="permissionOutboxResult",value = {
            @Result(property = "eventId", column = "event_id", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class),
            @Result(property = "claimToken", column = "claim_token", javaType = UUID.class,
                    jdbcType = JdbcType.OTHER, typeHandler = ObjectTypeHandler.class)
    })
    PermissionOutboxEvent findById(@Param("eventId") UUID eventId);

    /**
     * 一条 SQL 完成选行加锁、批量领取和返回新值；Service 校验参数并管理短事务。
     * 每行生成新的 claimToken；attempts 是领取轮次。返回顺序不作保证。
     * 虽使用 @Select 接收结果集，affectData=true 表明它是写操作，不能缓存领取结果。
     */
    @Select(value = """
            WITH candidates AS (
                SELECT event_id
                FROM core.permission_event_outbox
                WHERE (status = 'PENDING' AND next_attempt_at <= CURRENT_TIMESTAMP)
                   OR (status = 'PROCESSING' AND locked_until <= CURRENT_TIMESTAMP)
                ORDER BY created_at, event_id
                LIMIT #{batchSize}
                FOR UPDATE SKIP LOCKED
            )
            UPDATE core.permission_event_outbox AS e
            SET status = 'PROCESSING',
                claim_token = gen_random_uuid(),
                locked_until = CURRENT_TIMESTAMP + (#{leaseSeconds} * INTERVAL '1 second'),
                attempts = e.attempts + 1
            FROM candidates AS c
            WHERE e.event_id = c.event_id
            RETURNING e.event_id, e.event_type, e.workspace_id, e.document_id, e.user_id,
                      e.workspace_permission_version, e.session_id, e.created_at, e.status,
                      e.published_at, e.attempts, e.next_attempt_at, e.claim_token, e.locked_until
            """, affectData = true)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @ResultMap("permissionOutboxResult")
    List<PermissionOutboxEvent> claimBatch(
            @Param("batchSize") int batchSize,
            @Param("leaseSeconds") int leaseSeconds);

    /** 返回 1 表示确认成功；返回 0 表示已完成、记录不存在或已被其他领取者接手。 */
    @Update("""
            UPDATE core.permission_event_outbox
            SET status = 'PUBLISHED',
                published_at = CURRENT_TIMESTAMP,
                claim_token = NULL,
                locked_until = NULL
            WHERE event_id = #{eventId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND claim_token = #{claimToken,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND status = 'PROCESSING'
            """)
    int markPublished(
            @Param("eventId") UUID eventId,
            @Param("claimToken") UUID claimToken);

    /** 仅本次领取者可以安排重试；attempts 在下一次领取时增加。 */
    @Update("""
            UPDATE core.permission_event_outbox
            SET status = 'PENDING',
                next_attempt_at = CURRENT_TIMESTAMP + (#{delaySeconds} * INTERVAL '1 second'),
                claim_token = NULL,
                locked_until = NULL
            WHERE event_id = #{eventId,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND claim_token = #{claimToken,jdbcType=OTHER,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
              AND status = 'PROCESSING'
            """)
    int scheduleRetry(
            @Param("eventId") UUID eventId,
            @Param("claimToken") UUID claimToken,
            @Param("delaySeconds") int delaySeconds);
}
