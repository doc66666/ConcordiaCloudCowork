package com.concordia.cloudcowork.core.file.service;

import com.concordia.cloudcowork.core.file.mapper.FileMapper;
import com.concordia.cloudcowork.core.file.storage.S3FileStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 每次最多 4 个，事务外访问存储；key 永不复用，重复删除安全，无需另引入 MQ。 */
@Configuration
@ConditionalOnProperty(name="app.files.enabled",havingValue="true")
public class FileCleanupJob {
    private static final Logger log=LoggerFactory.getLogger(FileCleanupJob.class);
    private final FileMapper files;
    private final S3FileStorage storage;
    public FileCleanupJob(FileMapper files,S3FileStorage storage) { this.files=files; this.storage=storage; }

    @Bean public ThreadPoolTaskScheduler fileCleanupScheduler() {
        var scheduler=new ThreadPoolTaskScheduler(); scheduler.setPoolSize(1); scheduler.setThreadNamePrefix("file-cleanup-"); return scheduler;
    }

    @Scheduled(scheduler="fileCleanupScheduler",fixedDelayString="${app.files.cleanup-interval-ms:30000}",initialDelayString="${app.files.cleanup-interval-ms:30000}")
    public void cleanup() {
        try {
            for(String key:files.claimCleanup()) {
                try { storage.delete(key); files.cleanupDone(key); }
                catch(RuntimeException e) {
                    files.cleanupFailed(key,e.getClass().getSimpleName());
                    log.warn("File object cleanup deferred: {}",key);
                }
            }
        } catch(RuntimeException e) { log.warn("File cleanup unavailable; durable tasks remain pending",e); }
    }
}
