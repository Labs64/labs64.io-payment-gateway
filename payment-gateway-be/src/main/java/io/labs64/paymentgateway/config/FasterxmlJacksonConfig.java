package io.labs64.paymentgateway.config;

import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.labs64.paymentgateway.model.PaymentTransaction;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Jackson 2 mapper for OpenAPI-generated DTOs that still use com.fasterxml annotations. */
@Configuration
public class FasterxmlJacksonConfig {

    @Bean
    public ObjectMapper objectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .addMixIn(PaymentTransaction.class, ResolutionFields.class)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Bean
    public JsonMapperBuilderCustomizer resolutionFieldsCustomizer() {
        return builder -> builder.addMixIn(PaymentTransaction.class, ResolutionFields.class);
    }

    private abstract static class ResolutionFields {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        abstract String getResolvedBy();

        @JsonInclude(JsonInclude.Include.NON_NULL)
        abstract OffsetDateTime getResolvedAt();

        @JsonInclude(JsonInclude.Include.NON_NULL)
        abstract String getResolutionReason();
    }
}
