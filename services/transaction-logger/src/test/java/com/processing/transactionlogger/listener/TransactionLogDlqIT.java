package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import com.processing.transactionlogger.model.Transaction;
import com.processing.transactionlogger.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@Testcontainers
@Import(TransactionLogDlqIT.DlqTopologyConfig.class)
class TransactionLogDlqIT {

    static {
        System.setProperty("spring.amqp.deserialization.trust.all", "true");
    }

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static RabbitMQContainer rabbitmq =
            new RabbitMQContainer("rabbitmq:3.13-management");

    private static final AtomicInteger STAN_SEQ = new AtomicInteger(100001);

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @TestConfiguration
    static class DlqTopologyConfig {

        @Bean
        DirectExchange smpTransactionsDlx() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue transactionLogDlq() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE)
                    .ttl(60_000)
                    .build();
        }

        @Bean
        Binding dlqBinding(DirectExchange smpTransactionsDlx, Queue transactionLogDlq) {
            return BindingBuilder.bind(transactionLogDlq)
                    .to(smpTransactionsDlx)
                    .with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }
    }

    @BeforeEach
    void cleanState() {
        jdbcTemplate.execute("TRUNCATE TABLE transactions RESTART IDENTITY CASCADE");
        amqpAdmin.purgeQueue(RabbitMQConfig.QUEUE, false);
        amqpAdmin.purgeQueue(RabbitMQConfig.DLQ_QUEUE, false);
    }

    @Test
    void shouldRoutePoisonMessageToDlqAndProcessSubsequentValidMessage() {
        // Arrange
        String brokenJson = "{\"id\": \"broken-json\", \"amount\": ";
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        Message poisonMessage = new Message(brokenJson.getBytes(StandardCharsets.UTF_8), props);

        String stan = String.format("%06d", STAN_SEQ.getAndIncrement());
        String rrn = "633700" + stan;
        TransactionRequest validRequest = new TransactionRequest(
                UUID.randomUUID(),
                "0100",
                stan,
                rrn,
                "4000001234567893",
                "000000",
                new BigDecimal("1500"),
                "643",
                "TERM0001",
                "POS",
                "MERCH0000000001",
                "5411",
                "ACQ001",
                "ISS001",
                new BigDecimal("25"),
                TransactionStatus.APPROVED,
                null,
                "AUTH01",
                12,
                Instant.now(),
                Instant.now()
        );

        // Act 1
        rabbitTemplate.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, poisonMessage);

        // Assert 1
        await().atMost(5, SECONDS)
                .pollInterval(100, MILLISECONDS)
                .untilAsserted(() -> {
                    QueueInformation dlqInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE);
                    QueueInformation mainInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.QUEUE);
                    assertThat(dlqInfo).isNotNull();
                    assertThat(dlqInfo.getMessageCount()).isEqualTo(1);
                    assertThat(mainInfo).isNotNull();
                    assertThat(mainInfo.getMessageCount()).isZero();
                });

        Message dlqMessage = rabbitTemplate.receive(RabbitMQConfig.DLQ_QUEUE, 1000);
        assertThat(dlqMessage).isNotNull();
        assertThat(new String(dlqMessage.getBody(), StandardCharsets.UTF_8)).isEqualTo(brokenJson);

        // Act 2
        rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, validRequest);

        // Assert 2
        await().atMost(5, SECONDS)
                .pollInterval(100, MILLISECONDS)
                .untilAsserted(() -> {
                    Optional<Transaction> stored = transactionRepository.findById(validRequest.id());
                    assertThat(stored).isPresent();
                    assertThat(stored.get().getStan()).isEqualTo(stan);
                    assertThat(stored.get().getRrn()).isEqualTo(rrn);
                    assertThat(stored.get().getPan()).isEqualTo(validRequest.pan());
                    assertThat(stored.get().getStatus()).isEqualTo(TransactionStatus.APPROVED);
                    QueueInformation mainInfo = amqpAdmin.getQueueInfo(RabbitMQConfig.QUEUE);
                    assertThat(mainInfo).isNotNull();
                    assertThat(mainInfo.getMessageCount()).isZero();
                });
    }
}
