package io.labs64.paymentgateway.repository;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** PostgreSQL tests. Each run creates and removes its own temporary schema. */
@Tag("postgres")
class DuplicatePaymentSuccessOutboxPostgresTest {
    private static final String TENANT = "test-tenant";
    private static String schema;
    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static HikariDataSource dataSource;
    private static TransactionTemplate transactions;

    @BeforeAll
    static void createSchema() throws IOException {
        final StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        final String url = setting(environment, "PAYMENT_GATEWAY_PG_IT_URL", "spring.datasource.url");
        final String username = setting(environment, "PAYMENT_GATEWAY_PG_IT_USER", "spring.datasource.username");
        final String password = setting(environment, "PAYMENT_GATEWAY_PG_IT_PASSWORD", "spring.datasource.password");
        final DriverManagerDataSource adminDataSource = new DriverManagerDataSource();
        adminDataSource.setUrl(url);
        adminDataSource.setUsername(username);
        adminDataSource.setPassword(password);
        admin = new JdbcTemplate(adminDataSource);
        final String testSchema = "payment_it_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + testSchema);
        schema = testSchema;

        final HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setSchema(schema);
        config.setUsername(username);
        config.setPassword(password);
        dataSource = new HikariDataSource(config);
        jdbc = new JdbcTemplate(dataSource);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        jdbc.execute("""
                CREATE TABLE payment_transaction (
                    id UUID PRIMARY KEY, tenant_id TEXT NOT NULL, payment_id UUID NOT NULL,
                    status TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
                )
                """);
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V13__duplicate_payment_success_outbox.sql")).execute(dataSource);
    }

    private static String setting(final StandardEnvironment environment, final String override, final String fallback) {
        final String value = environment.getProperty(override);
        return value == null || value.isBlank() ? environment.getRequiredProperty(fallback) : value;
    }

    @AfterAll
    static void dropSchema() {
        if (dataSource != null) {
            dataSource.close();
        }
        if (admin != null && schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @BeforeEach
    void clearTables() {
        jdbc.execute("TRUNCATE duplicate_payment_success_outbox, payment_transaction");
    }

    @Test
    void detectsOnlyASecondDistinctSuccessAndKeepsCorrelation() {
        final UUID paymentId = UUID.randomUUID();
        final UUID first = transaction(paymentId, "SUCCESS");
        final UUID second = transaction(paymentId, "PENDING");
        final DuplicatePaymentSuccessOutboxRepository repository = repository(-1);

        transactions.executeWithoutResult(status -> repository.recordDuplicateSuccess(TENANT, paymentId, first, "first"));
        assertThat(count()).isZero();

        transactions.executeWithoutResult(status -> {
            repository.recordDuplicateSuccess(TENANT, paymentId, second, "request-123");
            repository.recordDuplicateSuccess(TENANT, paymentId, second, "request-123");
        });
        final DuplicatePaymentSuccessOutboxRepository.Incident incident = repository.claim();
        assertThat(count()).isEqualTo(1);
        assertThat(incident.firstTransactionId()).isEqualTo(first);
        assertThat(incident.duplicateTransactionId()).isEqualTo(second);
        assertThat(incident.correlationId()).isEqualTo("request-123");
    }

    @Test
    void rollbackRemovesIncidentAlongWithTransactionUpdate() {
        final UUID paymentId = UUID.randomUUID();
        transaction(paymentId, "SUCCESS");
        final UUID second = transaction(paymentId, "PENDING");

        transactions.executeWithoutResult(status -> {
            repository(-1).recordDuplicateSuccess(TENANT, paymentId, second, null);
            jdbc.update("UPDATE payment_transaction SET status = 'SUCCESS' WHERE id = ?", second);
            status.setRollbackOnly();
        });

        assertThat(count()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM payment_transaction WHERE id = ?", String.class, second))
                .isEqualTo("PENDING");
    }

    @Test
    void expiredLeaseAllowsRecoveryAndRejectsOldOwner() {
        final UUID incidentId = insertIncident();
        final DuplicatePaymentSuccessOutboxRepository repository = repository(0);
        final DuplicatePaymentSuccessOutboxRepository.Incident first = repository.claim();
        expireLease(incidentId);
        final DuplicatePaymentSuccessOutboxRepository.Incident second = repository.claim();

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(second.attemptCount()).isEqualTo(1);
        assertThat(repository.retry(first, Duration.ZERO)).isFalse();
        repository.complete(first);
        assertThat(count()).isEqualTo(1);
        repository.complete(second);
        assertThat(count()).isZero();
    }

    @Test
    void retryLimitPausesAndIncreasingItResumesDelivery() {
        insertIncident();
        final DuplicatePaymentSuccessOutboxRepository limited = repository(0);
        final DuplicatePaymentSuccessOutboxRepository.Incident first = limited.claim();
        assertThat(limited.retry(first, Duration.ZERO)).isTrue();
        assertThat(limited.claim()).isNull();
        assertThat(count()).isEqualTo(1);

        final DuplicatePaymentSuccessOutboxRepository.Incident resumed = repository(-1).claim();
        assertThat(resumed.id()).isEqualTo(first.id());
        assertThat(resumed.attemptCount()).isEqualTo(2);
    }

    @Test
    void concurrentWorkersClaimDifferentIncidents() throws Exception {
        insertIncident();
        insertIncident();
        final DuplicatePaymentSuccessOutboxRepository repository = repository(-1);
        final CountDownLatch start = new CountDownLatch(1);
        final ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            final Future<DuplicatePaymentSuccessOutboxRepository.Incident> first = executor.submit(() -> {
                start.await();
                return transactions.execute(status -> repository.claim());
            });
            final Future<DuplicatePaymentSuccessOutboxRepository.Incident> second = executor.submit(() -> {
                start.await();
                return transactions.execute(status -> repository.claim());
            });
            start.countDown();
            final DuplicatePaymentSuccessOutboxRepository.Incident one = first.get(10, TimeUnit.SECONDS);
            final DuplicatePaymentSuccessOutboxRepository.Incident two = second.get(10, TimeUnit.SECONDS);
            assertThat(one).isNotNull();
            assertThat(two).isNotNull();
            assertThat(one.id()).isNotEqualTo(two.id());
        } finally {
            executor.shutdownNow();
        }
    }

    private static DuplicatePaymentSuccessOutboxRepository repository(final int maxRetries) {
        return new DuplicatePaymentSuccessOutboxRepository(jdbc, Duration.ofMinutes(5), maxRetries);
    }

    private static UUID transaction(final UUID paymentId, final String status) {
        final UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO payment_transaction (id, tenant_id, payment_id, status) VALUES (?, ?, ?, ?)",
                id, TENANT, paymentId, status);
        return id;
    }

    private static UUID insertIncident() {
        final UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO duplicate_payment_success_outbox
                    (id, tenant_id, payment_id, first_transaction_id, duplicate_transaction_id)
                VALUES (?, ?, ?, ?, ?)
                """, id, TENANT, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        return id;
    }

    private static void expireLease(final UUID id) {
        jdbc.update("UPDATE duplicate_payment_success_outbox SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?", id);
    }

    private static int count() {
        return jdbc.queryForObject("SELECT count(*) FROM duplicate_payment_success_outbox", Integer.class);
    }
}
