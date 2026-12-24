package io.labs64.paymentgateway.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Run scheduled workers in the gateway, not in the non-web migration job. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableScheduling
public class WorkerSchedulingConfiguration {

    @Bean
    @DependsOn({"dataSource", "entityManagerFactory"})
    public ThreadPoolTaskScheduler taskScheduler(final ThreadPoolTaskSchedulerBuilder builder) {
        return builder.build();
    }
}
