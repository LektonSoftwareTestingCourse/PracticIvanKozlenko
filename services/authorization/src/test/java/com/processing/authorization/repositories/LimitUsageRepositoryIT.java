package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    private static final LocalDate USAGE_DATE = LocalDate.of(2026, 1, 15);
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("1000");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("5000");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;
    @Autowired
    private TransactionTemplate transactions;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clearUsage() {
        jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void insertsFirstUsageAndReportsOneUpdatedRow() {
        String pan = uniquePan();

        int updated = upsert(pan, "250");

        assertThat(updated).isEqualTo(1);
        assertUsage(pan, "250");
    }

    @Test
    void addsToSameRowAndAcceptsExactlyTheDailyLimit() {
        String pan = uniquePan();
        upsert(pan, "250");

        int updated = upsert(pan, "750");

        assertThat(updated).isEqualTo(1);
        assertUsage(pan, "1000");
    }

    @Test
    void rejectsOneUnitOverTheDailyLimitWithoutChangingUsage() {
        String pan = uniquePan();
        upsert(pan, "900");

        int updated = upsert(pan, "101");

        assertThat(updated).isZero();
        assertUsage(pan, "900");
    }

    private int upsert(String pan, String amount) {
        return transactions.execute(status ->
                repository.upsertLimitUsage(pan, USAGE_DATE, new BigDecimal(amount), DAILY_LIMIT, MONTHLY_LIMIT));
    }

    private void assertUsage(String pan, String amount) {
        List<LimitUsage> rows = transactions.execute(status -> repository.findAll());
        assertThat(rows).singleElement().satisfies(stored -> {
            assertThat(stored.getPan()).isEqualTo(pan);
            assertThat(stored.getUsageDate()).isEqualTo(USAGE_DATE);
            assertThat(stored.getDailyAmount()).isEqualByComparingTo(amount);
            assertThat(stored.getMonthlyAmount()).isEqualByComparingTo(amount);
        });
    }

    private static String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
