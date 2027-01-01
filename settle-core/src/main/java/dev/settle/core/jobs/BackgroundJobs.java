package dev.settle.core.jobs;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * One scheduler for each background job. A new job gets one here and names it in its
 * {@code @Scheduled}; ArchitectureTest fails if it shares one.
 */
@Configuration(proxyBeanMethods = false)
class BackgroundJobs {

    @Bean
    JobScheduler outboxJob() {
        return new JobScheduler("outbox");
    }

    @Bean
    JobScheduler resolutionJob() {
        return new JobScheduler("resolution");
    }

    @Bean
    JobScheduler settlementJob() {
        return new JobScheduler("settlement");
    }

    @Bean
    JobScheduler clockJob() {
        return new JobScheduler("clock");
    }

    @Bean
    JobScheduler reconciliationJob() {
        return new JobScheduler("reconciliation");
    }
}
