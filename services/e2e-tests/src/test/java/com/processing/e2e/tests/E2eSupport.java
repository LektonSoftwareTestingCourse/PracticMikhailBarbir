package com.processing.e2e.tests;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.RestAssured;
import io.restassured.response.Response;

import java.math.BigDecimal;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;

public final class E2eSupport {

    public static final String GATEWAY_URL = System.getProperty(
            "gateway.url",
            System.getenv().getOrDefault("GATEWAY_URL", "http://localhost:8080"));

    public static final String NOTIFICATION_URL = System.getProperty(
            "notification.url",
            System.getenv().getOrDefault("NOTIFICATION_URL", "http://localhost:8097"));

    public static final String RABBITMQ_MGMT_URL = System.getProperty(
            "rabbitmq.mgmt.url",
            System.getenv().getOrDefault("RABBITMQ_MGMT_URL", "http://localhost:15672"));

    private static final String RABBITMQ_USER = System.getProperty(
            "rabbitmq.user",
            System.getenv().getOrDefault("RABBITMQ_USER", "smp"));

    private static final String RABBITMQ_PASSWORD = System.getProperty(
            "rabbitmq.password",
            System.getenv().getOrDefault("RABBITMQ_PASSWORD", "smp"));

    private static final String DB_HOST = System.getProperty(
            "db.host",
            System.getenv().getOrDefault("DB_HOST", "localhost"));

    private static final String DB_PORT = System.getProperty(
            "db.port",
            System.getenv().getOrDefault("DB_PORT", "5432"));

    private static final String DB_NAME = System.getProperty(
            "db.name",
            System.getenv().getOrDefault("DB_NAME", "smp_db"));

    private static final String DB_USER = System.getProperty(
            "db.user",
            System.getenv().getOrDefault("DB_USER", "smp_user"));

    private static final String DB_PASSWORD = System.getProperty(
            "db.password",
            System.getenv().getOrDefault("DB_PASSWORD", "smp_password"));

    private static final String JDBC_URL =
            "jdbc:postgresql://" + DB_HOST + ":" + DB_PORT + "/" + DB_NAME;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final AtomicInteger STAN_SEQ =
            new AtomicInteger(ThreadLocalRandom.current().nextInt(100_000, 800_000));

    private static final AtomicInteger TERM_SEQ =
            new AtomicInteger(ThreadLocalRandom.current().nextInt(10_000, 80_000));

    private E2eSupport() {
    }

    public static void waitForStackReady() {
        await().atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions()
                .until(() -> {
                    Response health = RestAssured.given()
                            .baseUri(GATEWAY_URL)
                            .get("/health");
                    if (health.getStatusCode() != 200) {
                        return false;
                    }
                    String overall = health.jsonPath().getString("status");
                    Response ns = RestAssured.given()
                            .baseUri(NOTIFICATION_URL)
                            .get("/actuator/health");
                    return "ok".equalsIgnoreCase(overall) && ns.getStatusCode() == 200;
                });
    }

    public static String nextStan() {
        int value = 100_000 + (STAN_SEQ.getAndIncrement() % 899_999);
        return String.format("%06d", value);
    }

    public static String nextTerminalId() {
        int value = TERM_SEQ.getAndIncrement() % 100_000;
        return String.format("TRM%05d", value);
    }

    public static String createCard(
            BigDecimal initialBalance,
            BigDecimal dailyLimit,
            BigDecimal monthlyLimit) {
        String cardholder = "E-E USER " + randomLetters(8);
        String body = String.format(
                "{\"bin\":\"400000\",\"cardholderName\":\"%s\",\"currencyCode\":\"643\","
                        + "\"dailyLimit\":%s,\"monthlyLimit\":%s,\"initialBalance\":%s}",
                cardholder, dailyLimit.toPlainString(), monthlyLimit.toPlainString(),
                initialBalance.toPlainString());

        Response response = RestAssured.given()
                .baseUri(GATEWAY_URL)
                .contentType("application/json")
                .body(body)
                .post("/api/cards");

        assertEquals(response.getStatusCode(), 201,
                "Card creation failed: " + response.asString());
        String pan = response.jsonPath().getString("pan");
        assertNotNull(pan, "Created card PAN must not be null");
        return pan;
    }

    public static Response sendAuthorization(
            String pan,
            BigDecimal amount,
            String stan,
            String terminalId) {
        String now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        String body = String.format(
                "{\"mti\":\"0100\",\"stan\":\"%s\",\"pan\":\"%s\",\"processingCode\":\"000000\","
                        + "\"amount\":%s,\"currencyCode\":\"643\","
                        + "\"transmissionDateTime\":\"%s\","
                        + "\"terminalId\":\"%s\",\"terminalType\":\"POS\","
                        + "\"merchantId\":\"MERCH0000000001\",\"mcc\":\"5411\","
                        + "\"acquirerId\":\"ACQ001\"}",
                stan, pan, amount.toPlainString(), now, terminalId);

        return RestAssured.given()
                .baseUri(GATEWAY_URL)
                .contentType("application/json")
                .body(body)
                .post("/api/transactions");
    }

    public static Response sendRollback(String pan, String rrn, BigDecimal amount) {
        String body = String.format(
                "{\"rrn\":\"%s\",\"pan\":\"%s\",\"amount\":%s}",
                rrn, pan, amount.toPlainString());

        return RestAssured.given()
                .baseUri(GATEWAY_URL)
                .contentType("application/json")
                .body(body)
                .post("/api/cards/" + pan + "/rollback");
    }

    public static BigDecimal getCardBalanceViaGateway(String pan) {
        Response response = RestAssured.given()
                .baseUri(GATEWAY_URL)
                .get("/api/cards/" + pan);
        assertEquals(response.getStatusCode(), 200,
                "GET /api/cards/" + pan + " failed: " + response.asString());
        return new BigDecimal(response.jsonPath().getString("availableBalance"));
    }

    public static Response searchTransactionsViaGateway(String stan, String pan) {
        return RestAssured.given()
                .baseUri(GATEWAY_URL)
                .queryParam("stan", stan)
                .queryParam("pan", pan)
                .get("/api/transactions/search");
    }

    public static Map<String, Object> findLoggedTransactionByStan(String stan, String pan) {
        Response response = searchTransactionsViaGateway(stan, pan);
        if (response.getStatusCode() != 200) {
            return null;
        }
        List<Map<String, Object>> list = response.jsonPath().getList("transactions");
        if (list == null) {
            return null;
        }
        for (Map<String, Object> tx : list) {
            if (stan.equals(tx.get("stan"))) {
                return tx;
            }
        }
        return null;
    }

    public static int getNotificationsTotalElements() {
        Response response = RestAssured.given()
                .baseUri(NOTIFICATION_URL)
                .queryParam("page", 0)
                .queryParam("size", 1)
                .get("/api/notifications");
        assertEquals(response.getStatusCode(), 200,
                "Notification service /api/notifications failed");
        return response.jsonPath().getInt("totalElements");
    }

    public static boolean notificationExistsForPanAndType(String pan, String eventType) {
        Response response = RestAssured.given()
                .baseUri(NOTIFICATION_URL)
                .queryParam("page", 0)
                .queryParam("size", 50)
                .get("/api/notifications");
        if (response.getStatusCode() != 200) {
            return false;
        }
        List<Map<String, Object>> content = response.jsonPath().getList("content");
        if (content == null) {
            return false;
        }
        for (Map<String, Object> item : content) {
            Object type = item.get("eventType");
            Object payload = item.get("payload");
            if (eventType.equals(type) && payload != null && payload.toString().contains(pan)) {
                return true;
            }
        }
        return false;
    }

    public static void publishPoisonToTransactionsExchange(String payload) throws Exception {
        Map<String, Object> properties = new HashMap<>();
        properties.put("content_type", "application/json");
        properties.put("delivery_mode", 2);

        Map<String, Object> body = new HashMap<>();
        body.put("properties", properties);
        body.put("routing_key", "transaction.log");
        body.put("payload", payload);
        body.put("payload_encoding", "string");

        String json = OBJECT_MAPPER.writeValueAsString(body);
        Response response = RestAssured.given()
                .urlEncodingEnabled(false)
                .baseUri(RABBITMQ_MGMT_URL)
                .auth().preemptive().basic(RABBITMQ_USER, RABBITMQ_PASSWORD)
                .contentType("application/json")
                .body(json)
                .post("/api/exchanges/%2F/smp.transactions/publish");

        assertEquals(response.getStatusCode(), 200,
                "RabbitMQ publish via Management API failed: " + response.asString());
    }

    public static boolean dlqContainsMarker(String marker) {
        String body = "{\"count\":50,\"ackmode\":\"ack_requeue_true\",\"encoding\":\"auto\"}";
        Response response = RestAssured.given()
                .urlEncodingEnabled(false)
                .baseUri(RABBITMQ_MGMT_URL)
                .auth().preemptive().basic(RABBITMQ_USER, RABBITMQ_PASSWORD)
                .contentType("application/json")
                .body(body)
                .post("/api/queues/%2F/transaction-log-dlq/get");
        if (response.getStatusCode() != 200) {
            return false;
        }
        try {
            JsonNode array = OBJECT_MAPPER.readTree(response.asString());
            if (!array.isArray()) {
                return false;
            }
            for (JsonNode msg : array) {
                JsonNode payloadNode = msg.get("payload");
                if (payloadNode != null && payloadNode.asText().contains(marker)) {
                    return true;
                }
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    public static BigDecimal queryDbCardBalance(String pan) throws SQLException {
        String sql = "SELECT available_balance FROM cards WHERE pan = ? AND status != 'DELETED'";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pan);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return rs.getBigDecimal(1);
            }
        }
    }

    public static int queryDbReservationCount(String pan) throws SQLException {
        String sql = "SELECT COUNT(*) FROM reservations WHERE pan = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pan);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public static Map<String, Object> queryDbReservation(String pan, String rrn) throws SQLException {
        String sql = "SELECT status, reservation_amount FROM reservations WHERE pan = ? AND rrn = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pan);
            ps.setString(2, rrn);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, Object> row = new HashMap<>();
                row.put("status", rs.getString("status"));
                row.put("amount", rs.getBigDecimal("reservation_amount"));
                return row;
            }
        }
    }

    public static int queryDbRollbackCount(String pan, String rrn) throws SQLException {
        String sql = "SELECT COUNT(*) FROM reservation_rollbacks WHERE pan = ? AND rrn = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pan);
            ps.setString(2, rrn);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    public static BigDecimal[] queryDbLimitUsage(String pan, LocalDate usageDate) throws SQLException {
        String sql = "SELECT daily_amount, monthly_amount FROM limit_usage WHERE pan = ? AND usage_date = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pan);
            ps.setDate(2, Date.valueOf(usageDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new BigDecimal[] {rs.getBigDecimal("daily_amount"), rs.getBigDecimal("monthly_amount")};
            }
        }
    }

    public static Map<String, Object> queryDbTransaction(String stan, String pan) throws SQLException {
        String sql = "SELECT status, rrn, amount, auth_code, decline_reason "
                + "FROM transactions WHERE stan = ? AND pan = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, stan);
            ps.setString(2, pan);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, Object> row = new HashMap<>();
                row.put("status", rs.getString("status"));
                row.put("rrn", rs.getString("rrn"));
                row.put("amount", rs.getBigDecimal("amount"));
                row.put("authCode", rs.getString("auth_code"));
                row.put("declineReason", rs.getString("decline_reason"));
                return row;
            }
        }
    }

    public static int queryDbOutboxCount(String pan, String eventType) throws SQLException {
        String sql = "SELECT COUNT(*) FROM outbox_event WHERE event_type = ? AND payload LIKE ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, eventType);
            ps.setString(2, "%" + pan + "%");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static Connection openConnection() throws SQLException {
        return DriverManager.getConnection(JDBC_URL, DB_USER, DB_PASSWORD);
    }

    private static String randomLetters(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        }
        return sb.toString();
    }
}
