package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardPersistenceMapperImpl.class})
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;
    @Autowired
    private TransactionTemplate transactions;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private Flyway flyway;

    @BeforeEach
    void clearCards() {
        jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void readsAllCardFieldsAfterCommit() {
        Card card = activeCard(uniquePan());

        transactions.executeWithoutResult(status -> repository.create(card));

        Card stored = transactions.execute(status -> repository.findByPan(card.pan()).orElseThrow());
        assertThat(stored).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(card);
    }

    @Test
    void rejectsActivePanDuplicateAndKeepsOriginal() {
        Card original = activeCard(uniquePan());
        Card duplicate = activeCard(original.pan());
        transactions.executeWithoutResult(status -> repository.create(original));

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> repository.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);

        Card stored = transactions.execute(status -> repository.findByPan(original.pan()).orElseThrow());
        assertThat(stored.id()).isEqualTo(original.id());
    }

    @Test
    void allowsNewActiveCardWithPanOfSoftDeletedCard() {
        Card original = activeCard(uniquePan());
        Card replacement = activeCard(original.pan());
        transactions.executeWithoutResult(status -> {
            repository.create(original);
            repository.update(original.deleted());
        });

        transactions.executeWithoutResult(status -> repository.create(replacement));

        transactions.executeWithoutResult(status -> {
            assertThat(repository.findByPan(original.pan())).get().extracting(Card::id)
                    .isEqualTo(replacement.id());
            assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, original.pan()))
                    .containsExactlyInAnyOrder("ACTIVE", "DELETED");
        });
    }

    @Test
    void appliesAllCardMigrationsOnEmptyDatabase() {
        assertThat(flyway.info().applied())
                .extracting(migration -> migration.getVersion().getVersion())
                .containsExactly("5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8");
    }

    private static Card activeCard(String pan) {
        return new Card(UUID.randomUUID(), pan, "400000", "TEST CARDHOLDER", YearMonth.of(2029, 6),
                CardStatus.ACTIVE, "643", new BigDecimal("15000"), new BigDecimal("250000"),
                new BigDecimal("100000"), "ISS001", Instant.parse("2026-01-15T10:15:30Z"));
    }

    private static String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
