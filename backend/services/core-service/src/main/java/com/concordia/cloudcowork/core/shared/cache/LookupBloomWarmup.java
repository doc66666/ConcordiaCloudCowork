package com.concordia.cloudcowork.core.shared.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

/** 未就绪时普通查询回源。完整目录完成后才启用负判断；删除只会增加误判率，不清除 bit。 */
@Component
public class LookupBloomWarmup {
    private static final Logger log = LoggerFactory.getLogger(LookupBloomWarmup.class);
    private final LookupBloomFilter bloom;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public LookupBloomWarmup(LookupBloomFilter bloom, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.bloom = bloom; this.jdbc = jdbc; tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED); tx.setTimeout(15);
    }
    @EventListener(ApplicationReadyEvent.class)
    public void startup() { warm(true); }
    @Scheduled(fixedDelayString = "${app.lookup-cache.bloom-repair-ms:30000}", initialDelayString = "${app.lookup-cache.bloom-repair-ms:30000}")
    public void repair() { warm(false); }
    synchronized void warm(boolean force) {
        if (!bloom.enabled() || (!force && bloom.ready())) return;
        try {
            tx.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '2s'");
                jdbc.execute("SET LOCAL statement_timeout = '10s'");
                // 只在冷启动/丢失后的初始化使用共享表锁：等在途写提交，防止新建事务与快照交错造成漏项。
                // 普通 SELECT 不受影响；不能在 incomplete bitmap 上发布 ready。
                jdbc.execute("LOCK TABLE core.app_user, core.workspace, core.workspace_member, core.document_node IN SHARE MODE");
                bloom.invalidateReady();
                String generation = bloom.add(List.of());
                for (String table : List.of("app_user", "workspace", "workspace_member", "document_node")) {
                    long cursor = 0;
                    while (true) {
                        String columns = switch (table) { case "app_user" -> "id,email_normalized";
                            case "workspace_member" -> "id,workspace_id,user_id"; default -> "id"; };
                        // table/columns 都来自上面的固定枚举，不接受请求输入。按主键分页不 OFFSET。
                        List<Map<String,Object>> rows = jdbc.queryForList("SELECT " + columns + " FROM core." + table + " WHERE id > ? ORDER BY id LIMIT 500", cursor);
                        if (rows.isEmpty()) break;
                        List<String> ids = new ArrayList<>();
                        for (Map<String,Object> row : rows) {
                            cursor = ((Number)row.get("id")).longValue();
                            switch (table) {
                                case "app_user" -> { ids.add(LookupCacheKeys.user(cursor)); ids.add(LookupCacheKeys.userEmail((String)row.get("email_normalized"))); }
                                case "workspace" -> ids.add(LookupCacheKeys.workspace(cursor));
                                case "workspace_member" -> ids.add(LookupCacheKeys.member(((Number)row.get("workspace_id")).longValue(), ((Number)row.get("user_id")).longValue()));
                                case "document_node" -> ids.add(LookupCacheKeys.document(cursor));
                            }
                        }
                        if (!generation.equals(bloom.add(ids))) throw new IllegalStateException("Bloom reset during warmup");
                    }
                }
                bloom.markReady(generation);
            });
            log.info("Lookup Bloom directory ready");
        } catch (RuntimeException e) { log.warn("Lookup Bloom warmup deferred; normal cache/DB lookup remains available ({})", e.getClass().getSimpleName()); }
    }
}
