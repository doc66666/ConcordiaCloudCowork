package com.concordia.cloudcowork.core.chat;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnProperty(name = "app.chat.delivery-enabled", havingValue = "true")
public class ChatDeliveryConfig {
    @Bean
    public ThreadPoolTaskScheduler chatDeliveryScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("chat-delivery-");
        return scheduler;
    }
}
