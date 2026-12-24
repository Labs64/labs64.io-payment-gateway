package io.labs64.paymentgateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSchedulingConfigurationTest {

    @Test
    void schedulingIsEnabledForTheGatewayWebApplication() {
        new WebApplicationContextRunner()
                .withUserConfiguration(WebhookSchedulingConfiguration.class)
                .run(context -> {
                    assertThat(context).hasSingleBean(WebhookSchedulingConfiguration.class);
                    assertThat(context).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class);
                });
    }

    @Test
    void schedulingIsDisabledForTheNonWebMigrationJob() {
        new ApplicationContextRunner()
                .withUserConfiguration(WebhookSchedulingConfiguration.class)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(WebhookSchedulingConfiguration.class);
                    assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
                });
    }
}
