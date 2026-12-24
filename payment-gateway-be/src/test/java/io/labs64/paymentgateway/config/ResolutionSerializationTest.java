package io.labs64.paymentgateway.config;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.math.BigDecimal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import io.labs64.paymentgateway.model.PaymentTransaction;
import io.labs64.paymentgateway.model.ExecutePaymentResponse;
import io.labs64.paymentgateway.model.Payment;
import io.labs64.paymentgateway.model.NextAction;
import io.labs64.paymentgateway.model.PurchaseOrder;
import io.labs64.paymentgateway.model.ErrorResponse;
import io.labs64.paymentgateway.model.ErrorCode;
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

    @Test
    void webAndCacheMappersAgreeOnFullPaymentAndErrorResponses() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withUserConfiguration(FasterxmlJacksonConfig.class)
                .run(context -> {
                    final ObjectMapper cacheMapper = context.getBean(ObjectMapper.class);
                    final JsonMapper webMapper = context.getBean(JsonMapper.class);
                    final OffsetDateTime time = OffsetDateTime.parse("2026-12-17T10:00:00Z");
                    final UUID paymentId = UUID.fromString("abbd5c2c-c712-435a-8550-b0e9b9c2b756");
                    final Payment payment = Payment.builder().id(paymentId).createdAt(time).updatedAt(time)
                            .purchaseOrder(new PurchaseOrder().currency("USD").grossAmount(120L))
                            .extra(Map.of("amount", new BigDecimal("123456789.12345678901234567890123456789"))).build();
                    final PaymentTransaction transaction = PaymentTransaction.builder().id(UUID.randomUUID())
                            .paymentId(paymentId).createdAt(time).updatedAt(time)
                            .pspData(Map.of("reference", "example", "nested", Map.of("count", 2))).build();
                    final ExecutePaymentResponse response = new ExecutePaymentResponse().payment(payment)
                            .paymentTransaction(transaction)
                            .nextAction(new NextAction().type(NextAction.TypeEnum.REDIRECT)
                                    .details(Map.of("url", "https://example.test/checkout")));
                    final ErrorResponse error = new ErrorResponse().code(ErrorCode.INTERNAL_ERROR)
                            .message("failed").timestamp(time);
                    for (final Object value : new Object[] {response, error}) {
                        final Object cachedBody = cacheMapper.readerFor(Object.class)
                                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                                .readValue(cacheMapper.writeValueAsBytes(value));
                        final ObjectMapper preciseMapper = cacheMapper.copy()
                                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
                        final JsonNode cached = preciseMapper.readTree(cacheMapper.writeValueAsString(cachedBody));
                        assertThat(cached)
                                .isEqualTo(preciseMapper.readTree(webMapper.writeValueAsString(value)));
                    }
                });
    }

}
