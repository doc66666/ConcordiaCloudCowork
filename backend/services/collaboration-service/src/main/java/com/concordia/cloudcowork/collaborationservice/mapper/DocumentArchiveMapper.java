package com.concordia.cloudcowork.collaborationservice.mapper;

import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;

/** 仅访问 collaboration 自己的归档库。在线逐条追加不调用这里。 */
@Repository
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentArchiveMapper {
    private final JdbcTemplate jdbc;
    private final String scope;
    public DocumentArchiveMapper(@Qualifier("documentArchiveJdbc") JdbcTemplate jdbc,
                                 @Value("${app.document-log.scope}") String scope) { this.jdbc = jdbc; this.scope = scope; }
    public void create(long id) {
        jdbc.update("INSERT INTO collaboration.document_state(scope,document_id) VALUES (?,?) ON CONFLICT DO NOTHING", scope, id);
    }
    public DocumentSnapshot snapshot(long id, boolean lock, boolean skipLocked) {
        var rows = jdbc.query("SELECT archived_seq,snapshot,deleted,recovery_id FROM collaboration.document_state WHERE scope=? AND document_id=?"
                        + (lock ? " FOR UPDATE" + (skipLocked ? " SKIP LOCKED" : "") : ""),
                (rs, n) -> { var snapshot=new DocumentSnapshot(rs.getLong(1),rs.getBytes(2));
                    snapshot.setDeleted(rs.getBoolean(3));snapshot.setRecoveryId(rs.getString(4));return snapshot; }, scope, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public List<Long> due() {
        return jdbc.queryForList("""
            SELECT s.document_id FROM collaboration.document_state s
            WHERE s.scope=? AND NOT s.deleted AND s.next_archive_at<=now()
              AND NOT EXISTS (SELECT 1 FROM collaboration.document_recovery r
                  WHERE r.scope=s.scope AND r.document_id=s.document_id
                    AND r.status IN ('PENDING','REBUILDING','FAILED'))
            ORDER BY s.next_archive_at LIMIT 32
            """, Long.class, scope);
    }
    public void defer(long id,long delayMs) {
        jdbc.update("UPDATE collaboration.document_state SET next_archive_at=clock_timestamp()+(? * interval '1 millisecond') WHERE scope=? AND document_id=?", delayMs, scope, id);
    }
    public void markDeleted(long id) {
        jdbc.update("UPDATE collaboration.document_state SET deleted=true,next_archive_at=now() WHERE scope=? AND document_id=? AND NOT deleted",scope,id);
    }
    public List<Long> pendingCleanup() {
        return jdbc.queryForList("SELECT document_id FROM collaboration.document_state WHERE scope=? AND deleted AND NOT cleanup_completed AND next_archive_at<=now() ORDER BY next_archive_at,document_id LIMIT 32",Long.class,scope);
    }
    public int deleteUpdateBatch(long id,int batchSize) {
        return jdbc.update("""
                DELETE FROM collaboration.document_update
                WHERE scope=? AND document_id=? AND server_seq IN (
                    SELECT server_seq FROM collaboration.document_update
                    WHERE scope=? AND document_id=? ORDER BY server_seq LIMIT ?)
                """,scope,id,scope,id,batchSize);
    }
    public void completeCleanup(long id) {
        // 保留 deleted 行，ID 永不重用；防止 Redis 丢失后旧 JOIN 重建正文。
        jdbc.update("UPDATE collaboration.document_state SET snapshot=?,cleanup_completed=true WHERE scope=? AND document_id=? AND deleted",new byte[]{0,0},scope,id);
    }
    public List<ServerUpdateDto> readAfter(long id, long after, int count) {
        return jdbc.query("SELECT server_seq,client_instance_id,client_seq,payload FROM collaboration.document_update WHERE scope=? AND document_id=? AND server_seq>? ORDER BY server_seq LIMIT ?",
                (rs,n) -> {
                    var u = new ServerUpdateDto(); u.setDocumentId(id); u.setServerSeq(rs.getLong(1));
                    u.setClientInstanceId(rs.getString(2)); u.setClientSeq(rs.getLong(3)); u.setPayload(rs.getBytes(4)); return u;
                }, scope, id, after, count);
    }
    public void save(long id, List<ServerUpdateDto> updates, byte[] snapshot) {
        jdbc.batchUpdate("INSERT INTO collaboration.document_update(scope,document_id,server_seq,client_instance_id,client_seq,payload) VALUES (?,?,?,?::uuid,?,?)",
                updates, updates.size(), (ps,u) -> {
                    ps.setString(1,scope); ps.setLong(2,id); ps.setLong(3,u.getServerSeq());
                    ps.setString(4,u.getClientInstanceId()); ps.setLong(5,u.getClientSeq()); ps.setBytes(6,u.getPayload());
                });
        jdbc.update("UPDATE collaboration.document_state SET archived_seq=?,snapshot=? WHERE scope=? AND document_id=?",
                updates.getLast().getServerSeq(),snapshot,scope,id);
    }
}
