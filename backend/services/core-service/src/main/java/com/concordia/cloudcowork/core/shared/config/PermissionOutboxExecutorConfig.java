package com.concordia.cloudcowork.core.shared.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.rocketmq", name = "enabled", havingValue = "true")
public class PermissionOutboxExecutorConfig {
    @Bean
    @DependsOn("permissionEventProducer")
    public ThreadPoolTaskExecutor permissionOutboxExecutor(
            @Value("${outbox.dispatch.worker-count:4}") int workerCount) {
        if (workerCount < 1 || workerCount > 100) {
            throw new IllegalArgumentException("workerCount must be between 1 and 100");
        }
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workerCount);
        executor.setMaxPoolSize(workerCount);
        executor.setQueueCapacity(workerCount);
        executor.setThreadNamePrefix("outbox-worker-");
        // Dispatcher 的 Semaphore 将总在途任务数限制为 workerCount。
        // 此有界队列仅缓冲线程结束与新任务交接，不能用来提前领取大量待发事件。
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        // Spring 初始化和关闭线程池；依赖 Producer，关闭时先结束发送任务。
        return executor;
    }
}
