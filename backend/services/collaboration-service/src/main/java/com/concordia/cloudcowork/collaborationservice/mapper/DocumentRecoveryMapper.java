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
}
