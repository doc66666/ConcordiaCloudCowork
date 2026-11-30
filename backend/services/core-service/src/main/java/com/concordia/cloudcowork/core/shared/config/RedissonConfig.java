package com.concordia.cloudcowork.core.shared.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DataRedisProperties.class)
public class RedissonConfig {

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(DataRedisProperties redis,
            @Value("${app.redis-lock.watchdog-timeout-ms:30000}") long watchdogTimeoutMs) {
        return Redisson.create(buildConfig(redis, watchdogTimeoutMs));
    }

    // 单独生成配置便于测试，不在每个请求中创建连接池。
    Config buildConfig(DataRedisProperties redis, long watchdogTimeoutMs) {
        // 当前项目使用单节点 host/port；换部署方式时必须同时修改两个客户端，不能悄悄连错库。
        if (StringUtils.hasText(redis.getUrl()) || redis.getCluster() != null
                || redis.getSentinel() != null || redis.getMasterreplica() != null
                || StringUtils.hasText(redis.getSsl().getBundle())) {
            throw new IllegalArgumentException("Redisson currently supports Redis host/port configuration only, without SSL bundles");
        }
        if (watchdogTimeoutMs <= 0) {
            throw new IllegalArgumentException("Lock watchdog timeout must be positive");
        }
        Config config = new Config();
        config.setLockWatchdogTimeout(watchdogTimeoutMs);
        SingleServerConfig server = config.useSingleServer()
                .setAddress((redis.getSsl().isEnabled() ? "rediss://" : "redis://")
                        + redis.getHost() + ":" + redis.getPort())
                .setDatabase(redis.getDatabase())
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(8)
                .setSubscriptionConnectionMinimumIdleSize(1)
                .setSubscriptionConnectionPoolSize(2);
        if (StringUtils.hasText(redis.getUsername())) {
            config.setUsername(redis.getUsername());
        }
        if (StringUtils.hasText(redis.getPassword())) {
            config.setPassword(redis.getPassword());
        }
        if (redis.getConnectTimeout() != null) {
            server.setConnectTimeout(Math.toIntExact(redis.getConnectTimeout().toMillis()));
        }
        if (redis.getTimeout() != null) {
            server.setTimeout(Math.toIntExact(redis.getTimeout().toMillis()));
        }
        return config;
    }
}
