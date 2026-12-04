package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapper;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        CardRepositoryPersistenceAdapter.class,
        CardExpiryDateMapper.class,
        CardRepositoryIT.MapperConfig.class
})
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    private static final AtomicLong PAN_SEQ = new AtomicLong(100_000_001L);

    @Autowired
    private CardRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @TestConfiguration
    @ComponentScan(
            basePackageClasses = CardPersistenceMapper.class,
            useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(
                    type = FilterType.ASSIGNABLE_TYPE,
                    classes = CardPersistenceMapper.class
            )
    )
    static class MapperConfig {
    }

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE reservation_rollbacks, reservations, outbox_event, cards RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldCreateAndFindCardRoundTrip() {
        // Arrange
        Card card = newActiveCard(uniquePan());

        // Act
        repository.create(card);
        Optional<Card> found = repository.findByPan(card.pan());

        // Assert
        assertThat(found).isPresent();
        Card loaded = found.get();
        assertThat(loaded.id()).isEqualTo(card.id());
        assertThat(loaded.pan()).isEqualTo(card.pan());
        assertThat(loaded.bin()).isEqualTo(card.bin());
        assertThat(loaded.cardholderName()).isEqualTo(card.cardholderName());
        assertThat(loaded.expiryDate()).isEqualTo(card.expiryDate());
        assertThat(loaded.status()).isEqualTo(CardStatus.ACTIVE);
        assertThat(loaded.currencyCode()).isEqualTo("643");
        assertThat(loaded.dailyLimit()).isEqualByComparingTo(card.dailyLimit());
        assertThat(loaded.monthlyLimit()).isEqualByComparingTo(card.monthlyLimit());
        assertThat(loaded.availableBalance()).isEqualByComparingTo(card.availableBalance());
        assertThat(loaded.issuerId()).isEqualTo("ISS001");
    }

    @Test
    void shouldThrowPanCollisionExceptionWhenDuplicateActivePanCreated() {
        // Arrange
        String pan = uniquePan();
        repository.create(newActiveCard(pan));
        Card duplicate = newActiveCard(pan);

        // Act & Assert
        assertThatThrownBy(() -> repository.create(duplicate))
                .isInstanceOf(PanCollisionException.class);
    }

    @Test
    void shouldAllowReusingPanWhenPreviousCardIsDeleted() {
        // Arrange
        String pan = uniquePan();
        Card deletedCard = repository.create(newActiveCard(pan));
        repository.update(deletedCard.deleted());

        Optional<Card> hiddenByRestriction = repository.findByPan(pan);
        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM cards WHERE id = ?",
                String.class,
                deletedCard.id()
        );
        assertThat(hiddenByRestriction).isEmpty();
        assertThat(dbStatus).isEqualTo("DELETED");

        // Act
        Card replacement = newActiveCard(pan);
        Card savedReplacement = repository.create(replacement);
        Optional<Card> found = repository.findByPan(pan);

        // Assert
        assertThat(savedReplacement.id()).isEqualTo(replacement.id());
        assertThat(found).isPresent();
        assertThat(found.get().id()).isEqualTo(replacement.id());
        assertThat(found.get().id()).isNotEqualTo(deletedCard.id());
        assertThat(found.get().status()).isEqualTo(CardStatus.ACTIVE);
    }

    @Test
    void shouldApplyAllFlywayMigrationsIncludingPartialUniqueIndex() {
        // Act
        List<String> versions = jdbcTemplate.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success = true AND version IS NOT NULL ORDER BY installed_rank",
                String.class
        );
        String indexDef = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE tablename = 'cards' AND indexname = 'uk_cards_pan'",
                String.class
        );

        // Assert
        assertThat(versions).contains("5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8");
        assertThat(indexDef)
                .contains("UNIQUE INDEX uk_cards_pan")
                .contains("WHERE ((status)::text <> 'DELETED'::text)");
    }

    private static String uniquePan() {
        return String.format("400000%010d", PAN_SEQ.getAndIncrement());
    }

    private static Card newActiveCard(String pan) {
        return new Card(
                UUID.randomUUID(),
                pan,
                pan.substring(0, 6),
                "IVAN IVANOV",
                YearMonth.of(2029, 11),
                CardStatus.ACTIVE,
                "643",
                new BigDecimal("150000"),
                new BigDecimal("3000000"),
                new BigDecimal("1000000"),
                "ISS001",
                Instant.now()
        );
    }
}
