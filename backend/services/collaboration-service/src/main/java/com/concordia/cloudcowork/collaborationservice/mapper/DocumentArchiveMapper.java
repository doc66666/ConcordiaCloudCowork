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
        var rows = jdbc.query("SELECT archived_seq,snapshot FROM collaboration.document_state WHERE scope=? AND document_id=?"
                        + (lock ? " FOR UPDATE" + (skipLocked ? " SKIP LOCKED" : "") : ""),
                (rs, n) -> new DocumentSnapshot(rs.getLong(1), rs.getBytes(2)), scope, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public List<Long> due() {
        return jdbc.queryForList("SELECT document_id FROM collaboration.document_state WHERE scope=? AND next_archive_at<=now() ORDER BY next_archive_at LIMIT 32", Long.class, scope);
    }
    public void defer(long id) {
        jdbc.update("UPDATE collaboration.document_state SET next_archive_at=now()+interval '1 second' WHERE scope=? AND document_id=?", scope, id);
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
                updates, 8, (ps,u) -> {
                    ps.setString(1,scope); ps.setLong(2,id); ps.setLong(3,u.getServerSeq());
                    ps.setString(4,u.getClientInstanceId()); ps.setLong(5,u.getClientSeq()); ps.setBytes(6,u.getPayload());
                });
        jdbc.update("UPDATE collaboration.document_state SET archived_seq=?,snapshot=? WHERE scope=? AND document_id=?",
                updates.getLast().getServerSeq(),snapshot,scope,id);
    }
}
