package com.concordia.cloudcowork.core.chat;

import org.apache.ibatis.annotations.*;
import org.apache.ibatis.type.ObjectTypeHandler;
import java.util.List;
import java.util.UUID;

@Mapper
public interface ChatDeliveryMapper {
    @Insert("""
        INSERT INTO core.chat_delivery(event_id, payload)
        VALUES (#{eventId,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}, #{payload})
        """)
    int insert(@Param("eventId") UUID eventId, @Param("payload") String payload);

    @Insert("""
        INSERT INTO core.chat_delivery(event_id, payload)
        VALUES (#{eventId,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}, #{payload})
        ON CONFLICT(event_id) DO UPDATE SET payload = core.chat_delivery.payload
        WHERE core.chat_delivery.payload::jsonb = EXCLUDED.payload::jsonb
        """)
    int insertIdempotent(@Param("eventId") UUID eventId, @Param("payload") String payload);

    // 一个语句完成领取；网络请求不持有数据库事务/行锁。
    @Select(value = """
        WITH ready AS (
            SELECT event_id FROM core.chat_delivery
            WHERE (status = 'PENDING' AND next_attempt_at <= CURRENT_TIMESTAMP)
               OR (status = 'PROCESSING' AND locked_until <= CURRENT_TIMESTAMP)
            ORDER BY next_attempt_at, created_at LIMIT 4 FOR UPDATE SKIP LOCKED
        )
        UPDATE core.chat_delivery d SET status = 'PROCESSING',
            attempts = LEAST(attempts + 1, 1000000),
            claim_token = #{token,typeHandler=org.apache.ibatis.type.ObjectTypeHandler},
            locked_until = CURRENT_TIMESTAMP + INTERVAL '30 seconds'
        FROM ready WHERE d.event_id = ready.event_id
        RETURNING d.event_id, d.claim_token, d.payload, d.attempts
        """, affectData = true)
    @Results({
        @Result(column = "event_id", property = "eventId", javaType = UUID.class, typeHandler = ObjectTypeHandler.class),
        @Result(column = "claim_token", property = "claimToken", javaType = UUID.class, typeHandler = ObjectTypeHandler.class)
    })
    List<ChatDelivery> claim(@Param("token") UUID token);

    @Update("""
        UPDATE core.chat_delivery SET status = 'DELIVERED', delivered_at = CURRENT_TIMESTAMP,
            claim_token = NULL, locked_until = NULL, last_error = NULL
        WHERE event_id = #{eventId,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
          AND status = 'PROCESSING'
          AND claim_token = #{claimToken,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
        """)
    int delivered(ChatDelivery event);

    @Update("""
        UPDATE core.chat_delivery SET status = CASE
            WHEN payload::jsonb ->> 'type' = 'DOCUMENT_RECOVERY_COMPLETED' THEN 'PENDING'
            WHEN attempts >= 12 THEN 'FAILED' ELSE 'PENDING' END,
            next_attempt_at = CURRENT_TIMESTAMP + (LEAST(300, LEAST(attempts, 8) * LEAST(attempts, 8) * 5) * INTERVAL '1 second'),
            claim_token = NULL, locked_until = NULL, last_error = #{error}
        WHERE event_id = #{event.eventId,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
          AND status = 'PROCESSING'
          AND claim_token = #{event.claimToken,typeHandler=org.apache.ibatis.type.ObjectTypeHandler}
        """)
    int retry(@Param("event") ChatDelivery event, @Param("error") String error);
}
