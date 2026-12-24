package io.labs64.paymentgateway.config;

import java.time.OffsetDateTime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.labs64.paymentgateway.model.PaymentTransaction;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ResolutionSerializationTest {
    @Test
    void resolutionFieldsAreAbsentUnlessSet() throws Exception {
        final ObjectMapper mapper = new FasterxmlJacksonConfig().objectMapper();
        final JsonNode ordinary = mapper.readTree(mapper.writeValueAsString(PaymentTransaction.builder().build()));
        assertThat(ordinary.has("resolvedBy")).isFalse();
        assertThat(ordinary.has("resolvedAt")).isFalse();
        assertThat(ordinary.has("resolutionReason")).isFalse();
        final JsonNode resolved = mapper.readTree(mapper.writeValueAsString(PaymentTransaction.builder()
                .resolvedBy("operator-1").resolvedAt(OffsetDateTime.parse("2026-12-17T10:00:00Z"))
                .resolutionReason("Confirmed").build()));
        assertThat(resolved.get("resolvedBy").asText()).isEqualTo("operator-1");
        assertThat(resolved.hasNonNull("resolvedAt")).isTrue();
        assertThat(resolved.get("resolutionReason").asText()).isEqualTo("Confirmed");
    }
    @Test
    void webAndIdempotencyMappersSerializeTheSameResolutionFields() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JacksonAutoConfiguration.class))
                .withUserConfiguration(FasterxmlJacksonConfig.class)
                .run(context -> {
                    final ObjectMapper cacheMapper = context.getBean(ObjectMapper.class);
                    final JsonMapper webMapper = context.getBean(JsonMapper.class);
                    final PaymentTransaction transaction = PaymentTransaction.builder().build();
                    final JsonNode cached = cacheMapper.valueToTree(transaction);
                    final JsonNode web = cacheMapper.readTree(webMapper.writeValueAsString(transaction));

                    assertThat(web).isEqualTo(cached);
                    assertThat(web.has("resolvedBy")).isFalse();
                    assertThat(web.has("resolvedAt")).isFalse();
                    assertThat(web.has("resolutionReason")).isFalse();
                });
    }

}
