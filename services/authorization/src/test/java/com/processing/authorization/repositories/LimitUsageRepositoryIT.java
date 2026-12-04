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
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    private static final AtomicLong PAN_SEQ = new AtomicLong(200000001L);

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldCreateRecordOnFirstUpsert() {
        // Arrange
        String pan = uniquePan();
        LocalDate date = LocalDate.of(2026, 12, 3);
        BigDecimal amount = new BigDecimal("1000");
        BigDecimal dailyLimit = new BigDecimal("5000");
        BigDecimal monthlyLimit = new BigDecimal("20000");

        // Act
        Integer updated = transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, date, amount, dailyLimit, monthlyLimit)
        );

        // Assert
        List<LimitUsage> records = transactionTemplate.execute(status -> repository.findAll());
        assertThat(updated).isEqualTo(1);
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().getPan()).isEqualTo(pan);
        assertThat(records.getFirst().getUsageDate()).isEqualTo(date);
        assertThat(records.getFirst().getDailyAmount()).isEqualByComparingTo("1000");
        assertThat(records.getFirst().getMonthlyAmount()).isEqualByComparingTo("1000");
    }

    @Test
    void shouldAccumulateAtomicallyWithoutDuplicatesOnRepeatedUpsert() {
        // Arrange
        String pan = uniquePan();
        LocalDate date = LocalDate.of(2026, 12, 3);
        BigDecimal dailyLimit = new BigDecimal("5000");
        BigDecimal monthlyLimit = new BigDecimal("20000");
        transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, date, new BigDecimal("1500"), dailyLimit, monthlyLimit)
        );

        // Act
        Integer updated = transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, date, new BigDecimal("2000"), dailyLimit, monthlyLimit)
        );

        // Assert
        List<LimitUsage> records = transactionTemplate.execute(status -> repository.findAll());
        assertThat(updated).isEqualTo(1);
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().getDailyAmount()).isEqualByComparingTo("3500");
        assertThat(records.getFirst().getMonthlyAmount()).isEqualByComparingTo("3500");
    }

    @Test
    void shouldRejectUpsertExceedingDailyLimitAndAllowExactBoundary() {
        // Arrange
        String pan = uniquePan();
        LocalDate date = LocalDate.of(2026, 12, 3);
        BigDecimal dailyLimit = new BigDecimal("5000");
        BigDecimal monthlyLimit = new BigDecimal("20000");
        transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, date, new BigDecimal("3000"), dailyLimit, monthlyLimit)
        );

        // Act 1
        Integer rejected = transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, date, new BigDecimal("2001"), dailyLimit, monthlyLimit)
        );

        // Assert 1
        List<LimitUsage> afterRejection = transactionTemplate.execute(status -> repository.findAll());
        assertThat(rejected).isZero();
        assertThat(afterRejection).hasSize(1);
        assertThat(afterRejection.getFirst().getDailyAmount()).isEqualByComparingTo("3000");
        assertThat(afterRejection.getFirst().getMonthlyAmount()).isEqualByComparingTo("3000");

        // Act 2
        Integer accepted = transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, date, new BigDecimal("2000"), dailyLimit, monthlyLimit)
        );

        // Assert 2
        List<LimitUsage> afterBoundary = transactionTemplate.execute(status -> repository.findAll());
        assertThat(accepted).isEqualTo(1);
        assertThat(afterBoundary.getFirst().getDailyAmount()).isEqualByComparingTo("5000");
        assertThat(afterBoundary.getFirst().getMonthlyAmount()).isEqualByComparingTo("5000");
    }

    @Test
    void shouldRejectUpsertExceedingMonthlyLimitAcrossDaysInSameMonth() {
        // Arrange
        String pan = uniquePan();
        LocalDate day1 = LocalDate.of(2026, 12, 1);
        LocalDate day2 = LocalDate.of(2026, 12, 2);
        BigDecimal dailyLimit = new BigDecimal("5000");
        BigDecimal monthlyLimit = new BigDecimal("6000");
        transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, day1, new BigDecimal("4000"), dailyLimit, monthlyLimit)
        );

        // Act
        Integer rejected = transactionTemplate.execute(
                status -> repository.upsertLimitUsage(pan, day2, new BigDecimal("2500"), dailyLimit, monthlyLimit)
        );

        // Assert
        List<LimitUsage> records = transactionTemplate.execute(status -> repository.findAll());
        assertThat(rejected).isZero();
        assertThat(records).hasSize(1);
        assertThat(records.getFirst().getUsageDate()).isEqualTo(day1);
        assertThat(records.getFirst().getMonthlyAmount()).isEqualByComparingTo("4000");
    }

    private static String uniquePan() {
        return String.format("400001%010d", PAN_SEQ.getAndIncrement());
    }
}
