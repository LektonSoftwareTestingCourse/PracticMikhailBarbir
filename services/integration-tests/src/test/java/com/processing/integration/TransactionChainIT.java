package com.processing.integration;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionChainIT {

    private static final Network NETWORK = Network.newNetwork();

    private static final WireMockServer WIRE_MOCK = startWireMock();

    private static final AtomicInteger STAN_SEQ = new AtomicInteger(700001);

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withDatabaseName("smp")
            .withUsername("smp")
            .withPassword("smp");

    @Container
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:3.13-management")
            .withNetwork(NETWORK)
            .withNetworkAliases("rabbitmq");

    @Container
    static GenericContainer<?> cardManagement = new GenericContainer<>("eclipse-temurin:21-jre-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("card-management")
            .withExposedPorts(8080)
            .withCopyFileToContainer(
                    jarFile("cardManagementJar", "../card-management/target/card-management-1.0.0.jar"),
                    "/app/app.jar")
            .withCommand("java", "-jar", "/app/app.jar")
            .withEnv("SERVER_PORT", "8080")
            .withEnv("POSTGRES_HOST", "postgres")
            .withEnv("POSTGRES_PORT", "5432")
            .withEnv("POSTGRES_USER", "smp")
            .withEnv("POSTGRES_PASSWORD", "smp")
            .withEnv("POSTGRES_DB", "smp")
            .withEnv("SPRING_RABBITMQ_HOST", "rabbitmq")
            .withEnv("SPRING_RABBITMQ_PORT", "5672")
            .withEnv("SPRING_RABBITMQ_USERNAME", "guest")
            .withEnv("SPRING_RABBITMQ_PASSWORD", "guest")
            .dependsOn(postgres, rabbitmq)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofSeconds(120)));

    @Container
    static GenericContainer<?> transactionLogger = new GenericContainer<>("eclipse-temurin:21-jre-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("transaction-logger")
            .withExposedPorts(8080)
            .withCopyFileToContainer(
                    jarFile("transactionLoggerJar", "../transaction-logger/target/transaction-logger-1.0.0.jar"),
                    "/app/app.jar")
            .withCommand("java", "-jar", "/app/app.jar")
            .withEnv("SERVER_PORT", "8080")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
            .withEnv("POSTGRES_HOST", "postgres")
            .withEnv("POSTGRES_PORT", "5432")
            .withEnv("POSTGRES_USER", "smp")
            .withEnv("POSTGRES_PASSWORD", "smp")
            .withEnv("POSTGRES_DB", "smp")
            .withEnv("SPRING_RABBITMQ_HOST", "rabbitmq")
            .withEnv("SPRING_RABBITMQ_PORT", "5672")
            .withEnv("SPRING_RABBITMQ_USERNAME", "guest")
            .withEnv("SPRING_RABBITMQ_PASSWORD", "guest")
            .dependsOn(postgres, rabbitmq, cardManagement)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofSeconds(120)));

    @Container
    static GenericContainer<?> authorization = new GenericContainer<>("eclipse-temurin:21-jre-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("authorization")
            .withExposedPorts(8080)
            .withCopyFileToContainer(
                    jarFile("authorizationJar", "../authorization/target/authorization-1.0.0.jar"),
                    "/app/app.jar")
            .withCommand("java", "-jar", "/app/app.jar")
            .withEnv("PORT", "8080")
            .withEnv("SERVER_PORT", "8080")
            .withEnv("POSTGRES_HOST", "postgres")
            .withEnv("POSTGRES_PORT", "5432")
            .withEnv("POSTGRES_USER", "smp")
            .withEnv("POSTGRES_PASSWORD", "smp")
            .withEnv("POSTGRES_DB", "smp")
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://host.testcontainers.internal:" + WIRE_MOCK.port())
            .dependsOn(postgres, cardManagement, transactionLogger)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofSeconds(120)));

    @Container
    static GenericContainer<?> switchService = new GenericContainer<>("eclipse-temurin:21-jre-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("switch")
            .withExposedPorts(8080)
            .withCopyFileToContainer(
                    jarFile("switchJar", "../switch/target/switch-1.0.0.jar"),
                    "/app/app.jar")
            .withCommand("java", "-jar", "/app/app.jar")
            .withEnv("PORT", "8080")
            .withEnv("SERVER_PORT", "8080")
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://host.testcontainers.internal:" + WIRE_MOCK.port())
            .withEnv("SPRING_RABBITMQ_HOST", "rabbitmq")
            .withEnv("SPRING_RABBITMQ_PORT", "5672")
            .withEnv("SPRING_RABBITMQ_USERNAME", "guest")
            .withEnv("SPRING_RABBITMQ_PASSWORD", "guest")
            .dependsOn(authorization, transactionLogger, rabbitmq)
            .waitingFor(Wait.forHttp("/health").forStatusCode(200).withStartupTimeout(Duration.ofSeconds(120)));

    private static JdbcTemplate jdbcTemplate;
    private static CachingConnectionFactory rabbitConnectionFactory;
    private static RabbitAdmin rabbitAdmin;

    @BeforeAll
    static void initClients() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword()
        );
        jdbcTemplate = new JdbcTemplate(dataSource);

        rabbitConnectionFactory = new CachingConnectionFactory(
                rabbitmq.getHost(),
                rabbitmq.getAmqpPort()
        );
        rabbitConnectionFactory.setUsername(rabbitmq.getAdminUsername());
        rabbitConnectionFactory.setPassword(rabbitmq.getAdminPassword());
        rabbitAdmin = new RabbitAdmin(rabbitConnectionFactory);
    }

    @AfterAll
    static void tearDownAll() {
        if (rabbitConnectionFactory != null) {
            rabbitConnectionFactory.destroy();
        }
        WIRE_MOCK.stop();
        NETWORK.close();
    }

    @BeforeEach
    void resetEnvironment() {
        WIRE_MOCK.resetAll();
        jdbcTemplate.execute(
                "TRUNCATE TABLE reservation_rollbacks, reservations, outbox_event, "
                + "cards, limit_usage, transactions RESTART IDENTITY CASCADE"
        );
        purgeIfExists("transaction-log");
        purgeIfExists("transaction-log-dlq");
        purgeIfExists("card-notifications");
        purgeIfExists("card-notifications-dlq");
    }

    @Test
    void shouldRouteApprovedTransactionEndToEndAndPersistTracesInAllServices() {
        // Arrange
        String cardMgmtBaseUrl = "http://" + cardManagement.getHost() + ":" + cardManagement.getMappedPort(8080);
        String switchBaseUrl = "http://" + switchService.getHost() + ":" + switchService.getMappedPort(8080);

        Response createCardResponse = RestAssured.given()
                .baseUri(cardMgmtBaseUrl)
                .contentType(ContentType.JSON)
                .body("""
                        {
                          "bin": "400000",
                          "cardholderName": "CHAIN INTEGRATION TEST",
                          "currencyCode": "643",
                          "dailyLimit": 50000,
                          "monthlyLimit": 500000,
                          "initialBalance": 100000
                        }
                        """)
                .when()
                .post("/api/cards")
                .then()
                .statusCode(201)
                .extract()
                .response();

        String pan = createCardResponse.jsonPath().getString("pan");
        assertThat(pan).hasSize(16).startsWith("400000");

        WIRE_MOCK.stubFor(get(urlEqualTo("/api/bin/400000"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"bin\":\"400000\",\"issuerId\":\"ISS001\",\"issuerName\":\"Test Bank 1\"}")));

        WIRE_MOCK.stubFor(post(urlEqualTo("/api/simulator/merchant/fee"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"acquirerFee\":250}")));

        String stan = String.format("%06d", STAN_SEQ.getAndIncrement());
        BigDecimal amount = new BigDecimal("12000");

        // Act: send transaction to Switch
        Response routeResponse = RestAssured.given()
                .baseUri(switchBaseUrl)
                .contentType(ContentType.JSON)
                .body(String.format("""
                        {
                          "mti": "0100",
                          "stan": "%s",
                          "pan": "%s",
                          "processingCode": "000000",
                          "amount": 12000,
                          "currencyCode": "643",
                          "transmissionDateTime": "2026-12-03T12:00:00Z",
                          "terminalId": "TERM0001",
                          "terminalType": "POS",
                          "merchantId": "MERCH0000000001",
                          "mcc": "5411",
                          "acquirerId": "ACQ001",
                          "issuerId": "ISS001"
                        }
                        """, stan, pan))
                .when()
                .post("/api/internal/route")
                .then()
                .statusCode(200)
                .extract()
                .response();

        // Assert 1
        assertThat(routeResponse.jsonPath().getString("status")).isEqualTo("APPROVED");
        assertThat(routeResponse.jsonPath().getString("responseCode")).isEqualTo("00");
        String rrn = routeResponse.jsonPath().getString("rrn");
        String authCode = routeResponse.jsonPath().getString("authCode");
        assertThat(rrn).isNotBlank().hasSize(12);
        assertThat(authCode).isNotBlank().hasSize(6);

        // Assert 2
        WIRE_MOCK.verify(1, getRequestedFor(urlEqualTo("/api/bin/400000")));
        WIRE_MOCK.verify(1, postRequestedFor(urlEqualTo("/api/simulator/merchant/fee")));

        // Assert 3
        await().atMost(5, SECONDS)
                .pollInterval(100, MILLISECONDS)
                .untilAsserted(() -> {
                    Map<String, Object> txRow = jdbcTemplate.queryForMap(
                            "SELECT stan, rrn, pan, status, amount, acquiring_fee, auth_code "
                            + "FROM transactions WHERE rrn = ?",
                            rrn
                    );
                    assertThat(txRow.get("stan")).isEqualTo(stan);
                    assertThat(txRow.get("pan")).isEqualTo(pan);
                    assertThat(txRow.get("status")).isEqualTo("APPROVED");
                    assertThat((BigDecimal) txRow.get("amount")).isEqualByComparingTo(amount);
                    assertThat((BigDecimal) txRow.get("acquiring_fee")).isEqualByComparingTo("250");
                    assertThat(txRow.get("auth_code")).isEqualTo(authCode);
                });

        // Assert 4
        Map<String, Object> limitRow = jdbcTemplate.queryForMap(
                "SELECT daily_amount, monthly_amount FROM limit_usage WHERE pan = ? AND usage_date = DATE '2026-12-03'",
                pan
        );
        assertThat((BigDecimal) limitRow.get("daily_amount")).isEqualByComparingTo(amount);
        assertThat((BigDecimal) limitRow.get("monthly_amount")).isEqualByComparingTo(amount);

        // Assert 5
        Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                "SELECT pan, reservation_amount, status FROM reservations WHERE rrn = ?",
                rrn
        );
        assertThat(reservationRow.get("pan")).isEqualTo(pan);
        assertThat((BigDecimal) reservationRow.get("reservation_amount")).isEqualByComparingTo(amount);
        assertThat(reservationRow.get("status")).isEqualTo("RESERVED");

        BigDecimal remainingBalance = jdbcTemplate.queryForObject(
                "SELECT available_balance FROM cards WHERE pan = ?",
                BigDecimal.class,
                pan
        );
        assertThat(remainingBalance).isEqualByComparingTo("88000");
    }

    private static WireMockServer startWireMock() {
        WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
        server.start();
        org.testcontainers.Testcontainers.exposeHostPorts(server.port());
        return server;
    }

    private static MountableFile jarFile(String propertyName, String fallbackRelativePath) {
        String configured = System.getProperty(propertyName);
        Path jarPath = Path.of(configured != null && !configured.isBlank() ? configured : fallbackRelativePath)
                .toAbsolutePath()
                .normalize();
        if (!jarPath.toFile().exists()) {
            throw new IllegalStateException("Service JAR not found at " + jarPath
                    + ". Build services first with mvn -f services/pom.xml package -DskipTests");
        }
        return MountableFile.forHostPath(jarPath);
    }

    private static void purgeIfExists(String queueName) {
        if (rabbitAdmin.getQueueInfo(queueName) != null) {
            rabbitAdmin.purgeQueue(queueName, false);
        }
    }
}
