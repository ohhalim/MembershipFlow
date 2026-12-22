package com.membershipflow.watchlist.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@ConditionalOnProperty(name = "app.alert.mail.enabled", havingValue = "true")
class AlertMailSchedulerConfig {

    static final String SCHEDULER = "alertMailScheduler";

    private static final int SHUTDOWN_WAIT_SECONDS = 8;

    @Bean(name = SCHEDULER, autowireCandidate = false)
    ThreadPoolTaskScheduler alertMailScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("alert-mail-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(SHUTDOWN_WAIT_SECONDS);
        return scheduler;
    }
}
