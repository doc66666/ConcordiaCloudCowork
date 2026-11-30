package com.concordia.cloudcowork.collaborationservice.mapper;

import com.concordia.cloudcowork.collaborationservice.model.entity.DocumentSnapshot;
import com.concordia.cloudcowork.collaborationservice.model.dto.ServerUpdateDto;
import com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Stage.ARCHIVE_DUE_DELAY;
import static com.concordia.cloudcowork.collaborationservice.monitoring.DocumentMetrics.Outcome.SUCCESS;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;

/** 仅访问 collaboration 自己的归档库。在线逐条追加不调用这里。 */
@Repository
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentArchiveMapper {
    private DocumentMetrics metrics = DocumentMetrics.NOOP;
    @Autowired public void setMetrics(DocumentMetrics metrics) {
        this.metrics = metrics;
    }
    private final JdbcTemplate jdbc;
    private final String scope;
    public DocumentArchiveMapper(@Qualifier("documentArchiveJdbc") JdbcTemplate jdbc,
                                 @Value("${app.document-log.scope}") String scope) { this.jdbc = jdbc; this.scope = scope; }
    public void create(long id) {
        jdbc.update("INSERT INTO collaboration.document_state(scope,document_id) VALUES (?,?) ON CONFLICT DO NOTHING", scope, id);
    }
    public DocumentSnapshot snapshot(long id, boolean lock, boolean skipLocked) {
        return state(id,lock,skipLocked,true);
    }
    /** 高频归档与耐久水位发布不读取 bytea，避免每批传输整份快照。 */
    public DocumentSnapshot metadata(long id, boolean lock, boolean skipLocked) {
        return state(id,lock,skipLocked,false);
    }
    private DocumentSnapshot state(long id, boolean lock, boolean skipLocked, boolean payload) {
        var rows = jdbc.query("SELECT snapshot_seq,"+(payload?"snapshot":"NULL::bytea")+",deleted,recovery_id,archived_seq FROM collaboration.document_state WHERE scope=? AND document_id=?"
                        + (lock ? " FOR UPDATE" + (skipLocked ? " SKIP LOCKED" : "") : ""),
                (rs, n) -> { var snapshot=new DocumentSnapshot(rs.getLong(1),rs.getBytes(2));
                    snapshot.setDeleted(rs.getBoolean(3));snapshot.setRecoveryId(rs.getString(4));
                    snapshot.setDurableSeq(rs.getLong(5));return snapshot; }, scope, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public List<Long> due() {
        return jdbc.query("""
            SELECT s.document_id, EXTRACT(EPOCH FROM (clock_timestamp()-s.next_archive_at)) AS due_delay_seconds
            FROM collaboration.document_state s
            WHERE s.scope=? AND NOT s.deleted AND s.next_archive_at<=now()
              AND NOT EXISTS (SELECT 1 FROM collaboration.document_recovery r
                  WHERE r.scope=s.scope AND r.document_id=s.document_id
                    AND r.status IN ('PENDING','REBUILDING','FAILED'))
            ORDER BY s.next_archive_at LIMIT 32
            """, (rs, row) -> {
                // 复用已有调度查询，以数据库时钟测量到期滞后；不是每条更新从接收到落库的等待。
                metrics.stageDuration(ARCHIVE_DUE_DELAY, SUCCESS,
                        (long) (Math.max(0, rs.getDouble("due_delay_seconds")) * 1_000_000_000));
                return rs.getLong("document_id");
            }, scope);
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
    /** 同时限制数量和 payload 总量，避免一次从 JDBC 拉回 64 个 1 MiB 更新。 */
    public List<ServerUpdateDto> snapshotUpdates(long id,long after,long through,int count,int byteBudget) {
        return jdbc.query("""
            SELECT server_seq,client_instance_id,client_seq,payload FROM (
                SELECT u.*,sum(octet_length(payload)) OVER (ORDER BY server_seq) AS bytes
                FROM (SELECT server_seq,client_instance_id,client_seq,payload
                      FROM collaboration.document_update WHERE scope=? AND document_id=?
                        AND server_seq>? AND server_seq<=? ORDER BY server_seq LIMIT ?) u
            ) bounded WHERE bytes<=? ORDER BY server_seq
            """,(rs,n)->{
                var u=new ServerUpdateDto();u.setDocumentId(id);u.setServerSeq(rs.getLong(1));
                u.setClientInstanceId(rs.getString(2));u.setClientSeq(rs.getLong(3));u.setPayload(rs.getBytes(4));return u;
            },scope,id,after,through,count,byteBudget);
    }
    public void save(long id, List<ServerUpdateDto> updates, byte[] snapshot) {
        // 保留给需要同时提交快照的离线恢复/维护调用；在线归档使用 saveUpdates。
        saveUpdates(id,updates);
        jdbc.update("UPDATE collaboration.document_state SET snapshot_seq=?,snapshot=? WHERE scope=? AND document_id=?",
                updates.getLast().getServerSeq(),snapshot,scope,id);
    }
    /** 调用者必须持有 state 行锁，批量增量和 durable 水位在同一事务提交。 */
    public void saveUpdates(long id, List<ServerUpdateDto> updates) {
        jdbc.batchUpdate("INSERT INTO collaboration.document_update(scope,document_id,server_seq,client_instance_id,client_seq,payload) VALUES (?,?,?,?::uuid,?,?)",
                updates, updates.size(), (ps,u) -> {
                    ps.setString(1,scope); ps.setLong(2,id); ps.setLong(3,u.getServerSeq());
                    ps.setString(4,u.getClientInstanceId()); ps.setLong(5,u.getClientSeq()); ps.setBytes(6,u.getPayload());
                });
        jdbc.update("UPDATE collaboration.document_state SET archived_seq=? WHERE scope=? AND document_id=?",
                updates.getLast().getServerSeq(),scope,id);
    }
    public List<Long> snapshotsDue() {
        return jdbc.queryForList("""
            SELECT s.document_id FROM collaboration.document_state s
            WHERE s.scope=? AND NOT s.deleted AND s.snapshot_seq<s.archived_seq AND s.next_snapshot_at<=now()
              AND NOT EXISTS (SELECT 1 FROM collaboration.document_recovery r
                  WHERE r.scope=s.scope AND r.document_id=s.document_id AND r.status IN ('PENDING','REBUILDING','FAILED'))
            ORDER BY s.next_snapshot_at,s.document_id LIMIT 32
            """,Long.class,scope);
    }
    public boolean deferSnapshotIfDue(long id,long delayMs) {
        return jdbc.update("""
            UPDATE collaboration.document_state s SET next_snapshot_at=clock_timestamp()+(? * interval '1 millisecond')
            WHERE s.scope=? AND s.document_id=? AND NOT s.deleted AND s.snapshot_seq<s.archived_seq AND s.next_snapshot_at<=now()
              AND NOT EXISTS (SELECT 1 FROM collaboration.document_recovery r
                  WHERE r.scope=s.scope AND r.document_id=s.document_id AND r.status IN ('PENDING','REBUILDING','FAILED'))
            """,delayMs,scope,id)==1;
    }
    /** codec 在事务外执行。CAS 拒绝已删除、恢复换代或另一合并者已推进的旧结果。 */
    public boolean saveSnapshot(long id,long expectedSeq,String recoveryId,long seq,byte[] payload,long delayMs) {
        return jdbc.update("""
            UPDATE collaboration.document_state s SET snapshot_seq=?,snapshot=?,
                next_snapshot_at=clock_timestamp()+(? * interval '1 millisecond')
            WHERE s.scope=? AND s.document_id=? AND NOT s.deleted AND s.snapshot_seq=?
              AND s.recovery_id=? AND s.archived_seq>=? AND ? > s.snapshot_seq
              AND NOT EXISTS (SELECT 1 FROM collaboration.document_recovery r
                  WHERE r.scope=s.scope AND r.document_id=s.document_id AND r.status IN ('PENDING','REBUILDING','FAILED'))
            """,seq,payload,delayMs,scope,id,expectedSeq,recoveryId,seq,seq)==1;
    }
}
