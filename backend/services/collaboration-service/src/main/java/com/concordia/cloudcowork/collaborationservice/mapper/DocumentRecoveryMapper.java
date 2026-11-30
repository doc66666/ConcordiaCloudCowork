package com.concordia.cloudcowork.collaborationservice.mapper;

import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentRecovery;
import com.concordia.cloudcowork.collaborationservice.model.enums.DocumentRecoveryStatus;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;

@Repository
@ConditionalOnProperty(prefix="app.document-log", name="enabled", havingValue="true")
public class DocumentRecoveryMapper {
    private final JdbcTemplate jdbc;
    private final String scope;
    public DocumentRecoveryMapper(@Qualifier("documentArchiveJdbc") JdbcTemplate jdbc,
            @Value("${app.document-log.scope}") String scope) { this.jdbc=jdbc; this.scope=scope; }

    /** 调用者持有 document_state 行锁，避免多节点创建两个恢复任务。 */
    public void request(long id, String base, String reason) {
        jdbc.update("""
            INSERT INTO collaboration.document_recovery(scope,document_id,base_recovery_id,recovery_id,reason)
            VALUES (?,?,?,?::uuid,?) ON CONFLICT(scope,document_id,base_recovery_id)
            DO UPDATE SET status='PENDING',attempts=0,next_attempt_at=now(),completed_at=NULL,
                recovery_id=EXCLUDED.recovery_id,reason=EXCLUDED.reason
            WHERE document_recovery.status='RESOLVED'
            """,scope,id,base,UUID.randomUUID().toString(),reason.substring(0,Math.min(256,reason.length())));
    }
    public boolean blocked(long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM collaboration.document_recovery WHERE scope=? AND document_id=? AND status IN ('PENDING','REBUILDING','FAILED'))",Boolean.class,scope,id));
    }
    public List<Long> due() {
        return jdbc.queryForList("SELECT document_id FROM collaboration.document_recovery WHERE scope=? AND status IN ('PENDING','REBUILDING') AND next_attempt_at<=now() ORDER BY next_attempt_at LIMIT 16",Long.class,scope);
    }
    public DocumentRecovery active(long id) {
        var rows=jdbc.query("SELECT recovery_id,status,attempts FROM collaboration.document_recovery WHERE scope=? AND document_id=? AND status IN ('PENDING','REBUILDING') ORDER BY created_at FOR UPDATE SKIP LOCKED",
            (rs,n)-> { var job=new DocumentRecovery(); job.setRecoveryId(rs.getString(1));job.setStatus(DocumentRecoveryStatus.valueOf(rs.getString(2)));job.setAttempts(rs.getInt(3));return job; },scope,id);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public void update(DocumentRecovery job, DocumentRecoveryStatus status, int attempts, long retryMs) {
        boolean terminal=status.terminal();
        jdbc.update("UPDATE collaboration.document_recovery SET status=?,attempts=?,next_attempt_at=clock_timestamp()+(? * interval '1 millisecond'),completed_at=CASE WHEN ? THEN now() ELSE NULL END,notification_pending=? WHERE scope=? AND recovery_id=?::uuid",
            status.name(),attempts,retryMs,terminal,status.requiresNotification(),scope,job.getRecoveryId());
    }
    public void setRecoveryId(long id,String recoveryId) {
        jdbc.update("UPDATE collaboration.document_state SET recovery_id=? WHERE scope=? AND document_id=?",recoveryId,scope,id);
    }
    public void preserveBaseline(DocumentRecovery job,long sequence,byte[] snapshot) {
        jdbc.update("UPDATE collaboration.document_recovery SET baseline_seq=?,baseline_snapshot=? WHERE scope=? AND recovery_id=?::uuid",
                sequence,snapshot,scope,job.getRecoveryId());
    }

    /** 单条 SQL 领取小批量任务，返回后行锁已释放，不把 HTTP 放进事务。 */
    public List<Map<String, Object>> claimNotifications(UUID claim) {
        return jdbc.queryForList("""
            WITH ready AS (
                SELECT recovery_id FROM collaboration.document_recovery
                WHERE scope=? AND notification_pending AND status IN ('DEGRADED','FAILED')
                  AND notification_next_at<=now()
                  AND (notification_locked_until IS NULL OR notification_locked_until<=now())
                ORDER BY notification_next_at,created_at LIMIT 4 FOR UPDATE SKIP LOCKED
            )
            UPDATE collaboration.document_recovery r SET notification_claim=?,
                notification_locked_until=now()+interval '60 seconds',
                notification_attempts=LEAST(notification_attempts+1,1000000)
            FROM ready WHERE r.scope=? AND r.recovery_id=ready.recovery_id
            RETURNING r.document_id,r.recovery_id,r.status
            """, scope,claim,scope);
    }

    public int notificationHandedOff(UUID recoveryId, UUID claim) {
        return jdbc.update("""
            UPDATE collaboration.document_recovery SET notification_pending=false,
                notification_handed_off_at=now(),notification_claim=NULL,
                notification_locked_until=NULL,notification_error=NULL
            WHERE scope=? AND recovery_id=? AND notification_pending AND notification_claim=?
            """,scope,recoveryId,claim);
    }

    public int retryNotification(UUID recoveryId, UUID claim, String error) {
        return jdbc.update("""
            UPDATE collaboration.document_recovery SET notification_claim=NULL,notification_locked_until=NULL,
                notification_error=?, notification_next_at=now()+
                  (LEAST(300,5*LEAST(notification_attempts,8)*LEAST(notification_attempts,8))*interval '1 second')
            WHERE scope=? AND recovery_id=? AND notification_pending AND notification_claim=?
            """,error,scope,recoveryId,claim);
    }
}
