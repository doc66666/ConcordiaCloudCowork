package com.concordia.cloudcowork.collaborationservice.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.document-log", name = "enabled", havingValue = "true")
public class DocumentArchiveConfig {
    @Bean(defaultCandidate = false, destroyMethod = "close")
    public HikariDataSource documentArchiveDataSource(
            @Value("${app.document-log.postgres.url}") String url,
            @Value("${app.document-log.postgres.username}") String username,
            @Value("${app.document-log.postgres.password}") String password) {
        var ds = new HikariDataSource();
        ds.setJdbcUrl(url); ds.setUsername(username); ds.setPassword(password);
        // 无生成键/RETURNING 的增量批写合并成多 VALUES INSERT；快照与增量仍同事务提交。
        ds.addDataSourceProperty("reWriteBatchedInserts", "true");
        ds.setMaximumPoolSize(4); ds.setConnectionTimeout(3000); ds.setPoolName("document-archive");
        // 首次部署的幂等 V1 建表；显式连接级锁避免多个实例同时创建 schema/table。
        try (var connection = ds.getConnection(); var statement = connection.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(723601781)");
            try { new ResourceDatabasePopulator(new ClassPathResource("db/document-store.sql")).populate(connection); }
            finally { statement.execute("SELECT pg_advisory_unlock(723601781)"); }
        } catch (Exception e) { ds.close(); throw new IllegalStateException("Cannot initialize document archive", e); }
        return ds;
    }
    @Bean(defaultCandidate = false)
    public JdbcTemplate documentArchiveJdbc(@Qualifier("documentArchiveDataSource") HikariDataSource ds) {
        var jdbc = new JdbcTemplate(ds); jdbc.setQueryTimeout(10); return jdbc;
    }
    @Bean(defaultCandidate = false)
    public TransactionTemplate documentArchiveTransactions(@Qualifier("documentArchiveDataSource") HikariDataSource ds) {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds)); tx.setTimeout(60); return tx;
    }
}
