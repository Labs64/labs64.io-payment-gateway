package io.labs64.paymentgateway.integration.auditflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.labs64.auditflow.client.AuditFlowClient;
import io.labs64.auditflow.client.RetryPolicy;
import io.labs64.paymentgateway.config.FasterxmlJacksonConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@Import(FasterxmlJacksonConfig.class)
@ConditionalOnProperty(prefix = AuditFlowProperties.PREFIX, name = "enabled", havingValue = "true")
@EnableConfigurationProperties(AuditFlowProperties.class)
public class AuditFlowConfiguration {

    @Bean
    AuditFlowClient auditFlowClient(final AuditFlowProperties properties,
            final ObjectMapper objectMapper) {
        return AuditFlowClient.builder()
                .baseUrl(properties.getUrl())
                .objectMapper(objectMapper)
                .defaultSourceSystem(properties.getSourceSystem())
                .connectTimeout(properties.getConnectTimeout())
                .requestTimeout(properties.getRequestTimeout())
                .retry(RetryPolicy.exponential(properties.getRetryMaxAttempts()))
                .build();
    }
}
