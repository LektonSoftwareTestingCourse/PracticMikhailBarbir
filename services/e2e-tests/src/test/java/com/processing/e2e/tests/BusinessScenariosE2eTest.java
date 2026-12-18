package com.processing.e2e.tests;

import io.restassured.response.Response;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.testng.Assert.*;

public class BusinessScenariosE2eTest {

    @BeforeClass
    public void waitForStack() {
        E2eSupport.waitForStackReady();
    }

    @Test(description = "SC-001: Покупка APPROVED — код 00, списание баланса и резерв, след в логгере и уведомлениях")
    public void sc001_purchaseApproved_updatesStateAndPersistsAsyncTrace() throws Exception {
        BigDecimal initialBalance = new BigDecimal("100000");
        BigDecimal dailyLimit = new BigDecimal("150000");
        BigDecimal monthlyLimit = new BigDecimal("500000");
        BigDecimal purchaseAmount = new BigDecimal("25000");

        String pan = E2eSupport.createCard(initialBalance, dailyLimit, monthlyLimit);
        String stan = E2eSupport.nextStan();
        String terminalId = E2eSupport.nextTerminalId();
        LocalDate txDate = LocalDate.now(ZoneOffset.UTC);

        Response response = E2eSupport.sendAuthorization(pan, purchaseAmount, stan, terminalId);

        assertEquals(response.getStatusCode(), 200, "Gateway HTTP status should be 200");
        assertEquals(response.jsonPath().getString("status"), "APPROVED");
        assertEquals(response.jsonPath().getString("responseCode"), "00");
        assertEquals(response.jsonPath().getString("stan"), stan);
        String rrn = response.jsonPath().getString("rrn");
        String authCode = response.jsonPath().getString("authCode");
        assertNotNull(rrn, "rrn must be present for APPROVED transaction");
        assertEquals(rrn.length(), 12, "rrn must be 12 chars");
        assertNotNull(authCode, "authCode must be present for APPROVED transaction");
        assertEquals(authCode.length(), 6, "authCode must be 6 chars");

        BigDecimal expectedBalance = initialBalance.subtract(purchaseAmount);
        assertEquals(E2eSupport.getCardBalanceViaGateway(pan).compareTo(expectedBalance), 0,
                "Gateway card balance must decrease exactly by purchase amount");
        assertEquals(E2eSupport.queryDbCardBalance(pan).compareTo(expectedBalance), 0,
                "DB cards.available_balance must decrease exactly by purchase amount");

        Map<String, Object> reservation = E2eSupport.queryDbReservation(pan, rrn);
        assertNotNull(reservation, "Reservation record must exist for APPROVED transaction");
        assertEquals(reservation.get("status"), "RESERVED");
        assertEquals(((BigDecimal) reservation.get("amount")).compareTo(purchaseAmount), 0);

        BigDecimal[] limits = E2eSupport.queryDbLimitUsage(pan, txDate);
        assertNotNull(limits, "limit_usage row must be created for APPROVED transaction");
        assertEquals(limits[0].compareTo(purchaseAmount), 0, "daily_amount must match purchase");
        assertEquals(limits[1].compareTo(purchaseAmount), 0, "monthly_amount must match purchase");

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    Map<String, Object> tx = E2eSupport.findLoggedTransactionByStan(stan, pan);
                    assertNotNull(tx, "Transaction must appear in Logger search");
                    assertEquals(tx.get("status"), "APPROVED");
                    assertEquals(tx.get("rrn"), rrn);
                    assertEquals(tx.get("authCode"), authCode);
                });

        Map<String, Object> dbTx = E2eSupport.queryDbTransaction(stan, pan);
        assertNotNull(dbTx, "Transaction must be persisted in transactions table");
        assertEquals(dbTx.get("status"), "APPROVED");
        assertEquals(dbTx.get("rrn"), rrn);

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .until(() -> E2eSupport.notificationExistsForPanAndType(pan, "CardServiceReserveEvent"));
        assertTrue(E2eSupport.queryDbOutboxCount(pan, "CardServiceReserveEvent") >= 1,
                "Outbox must record CardServiceReserveEvent");
    }

    @Test(description = "SC-002: Отказ 51 (недостаточно средств) - баланс не изменён, резерв и лимиты не созданы, след в логгере")
    public void sc002_insufficientFunds_declinesWith51AndLeavesStateUnchanged() throws Exception {
        BigDecimal initialBalance = new BigDecimal("5000");
        BigDecimal dailyLimit = new BigDecimal("100000");
        BigDecimal monthlyLimit = new BigDecimal("500000");
        BigDecimal purchaseAmount = new BigDecimal("12000");

        int notificationsBefore = E2eSupport.getNotificationsTotalElements();
        String pan = E2eSupport.createCard(initialBalance, dailyLimit, monthlyLimit);
        String stan = E2eSupport.nextStan();
        String terminalId = E2eSupport.nextTerminalId();
        LocalDate txDate = LocalDate.now(ZoneOffset.UTC);

        Response response = E2eSupport.sendAuthorization(pan, purchaseAmount, stan, terminalId);

        assertEquals(response.getStatusCode(), 200);
        assertEquals(response.jsonPath().getString("status"), "DECLINED");
        assertEquals(response.jsonPath().getString("responseCode"), "51");
        assertEquals(response.jsonPath().getString("declineReason"), "INSUFFICIENT_FUNDS");
        assertEquals(response.jsonPath().getString("stan"), stan);

        assertEquals(E2eSupport.getCardBalanceViaGateway(pan).compareTo(initialBalance), 0,
                "Card balance must stay unchanged on 51 decline");
        assertEquals(E2eSupport.queryDbCardBalance(pan).compareTo(initialBalance), 0);
        assertEquals(E2eSupport.queryDbReservationCount(pan), 0,
                "No reservation must be created on 51 decline");
        assertNull(E2eSupport.queryDbLimitUsage(pan, txDate),
                "No limit_usage record must be created on 51 decline");

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    Map<String, Object> tx = E2eSupport.findLoggedTransactionByStan(stan, pan);
                    assertNotNull(tx, "Declined 51 transaction must be logged");
                    assertEquals(tx.get("status"), "DECLINED");
                    assertEquals(tx.get("declineReason"), "INSUFFICIENT_FUNDS");
                });

        Map<String, Object> dbTx = E2eSupport.queryDbTransaction(stan, pan);
        assertNotNull(dbTx, "Declined 51 transaction must be persisted in transactions table");
        assertEquals(dbTx.get("status"), "DECLINED");
        assertEquals(dbTx.get("declineReason"), "INSUFFICIENT_FUNDS");
        assertEquals(E2eSupport.queryDbOutboxCount(pan, "CardServiceReserveEvent"), 0,
                "No CardServiceReserveEvent must be created on 51 decline");

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .until(() -> E2eSupport.getNotificationsTotalElements() > notificationsBefore);
    }

    @Test(description = "SC-003: Отказ 61 (превышен лимит) - баланс и счётчики limit_usage не изменились, след в логгере")
    public void sc003_exceedsDailyLimit_declinesWith61WithoutMutatingBalanceOrLimits() throws Exception {
        BigDecimal initialBalance = new BigDecimal("100000");
        BigDecimal dailyLimit = new BigDecimal("30000");
        BigDecimal monthlyLimit = new BigDecimal("200000");

        String pan = E2eSupport.createCard(initialBalance, dailyLimit, monthlyLimit);
        LocalDate txDate = LocalDate.now(ZoneOffset.UTC);

        BigDecimal firstAmount = new BigDecimal("20000");
        String stan1 = E2eSupport.nextStan();
        Response firstResp = E2eSupport.sendAuthorization(
                pan, firstAmount, stan1, E2eSupport.nextTerminalId());
        assertEquals(firstResp.getStatusCode(), 200);
        assertEquals(firstResp.jsonPath().getString("status"), "APPROVED");
        assertEquals(firstResp.jsonPath().getString("responseCode"), "00");

        BigDecimal balanceAfterFirst = initialBalance.subtract(firstAmount);

        BigDecimal secondAmount = new BigDecimal("15000");
        String stan2 = E2eSupport.nextStan();
        Response secondResp = E2eSupport.sendAuthorization(
                pan, secondAmount, stan2, E2eSupport.nextTerminalId());

        assertEquals(secondResp.getStatusCode(), 200);
        assertEquals(secondResp.jsonPath().getString("status"), "DECLINED");
        assertEquals(secondResp.jsonPath().getString("responseCode"), "61");
        assertEquals(secondResp.jsonPath().getString("declineReason"), "EXCEEDS_AMOUNT_LIMIT");
        assertEquals(secondResp.jsonPath().getString("stan"), stan2);

        assertEquals(E2eSupport.getCardBalanceViaGateway(pan).compareTo(balanceAfterFirst), 0,
                "Card balance must not change after 61 decline");
        assertEquals(E2eSupport.queryDbCardBalance(pan).compareTo(balanceAfterFirst), 0);
        assertEquals(E2eSupport.queryDbReservationCount(pan), 1,
                "Only first APPROVED transaction should create a reservation");

        BigDecimal[] limits = E2eSupport.queryDbLimitUsage(pan, txDate);
        assertNotNull(limits);
        assertEquals(limits[0].compareTo(firstAmount), 0,
                "daily_amount must remain equal to first purchase");
        assertEquals(limits[1].compareTo(firstAmount), 0,
                "monthly_amount must remain equal to first purchase");

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    Map<String, Object> tx = E2eSupport.findLoggedTransactionByStan(stan2, pan);
                    assertNotNull(tx, "Declined 61 transaction must be logged");
                    assertEquals(tx.get("status"), "DECLINED");
                    assertEquals(tx.get("declineReason"), "EXCEEDS_AMOUNT_LIMIT");
                });

        Map<String, Object> dbTx = E2eSupport.queryDbTransaction(stan2, pan);
        assertNotNull(dbTx, "Declined 61 transaction must be persisted in transactions table");
        assertEquals(dbTx.get("status"), "DECLINED");
        assertEquals(dbTx.get("declineReason"), "EXCEEDS_AMOUNT_LIMIT");
    }

    @Test(description = "SC-004: Возврат (rollback) - баланс восстановлен, повтор по тому же RRN отклоняется, след в уведомлениях")
    public void sc004_rollback_restoresBalanceAndRejectsDuplicateRrn() throws Exception {
        BigDecimal initialBalance = new BigDecimal("100000");
        BigDecimal dailyLimit = new BigDecimal("100000");
        BigDecimal monthlyLimit = new BigDecimal("500000");
        BigDecimal purchaseAmount = new BigDecimal("30000");

        String pan = E2eSupport.createCard(initialBalance, dailyLimit, monthlyLimit);
        String stan = E2eSupport.nextStan();

        Response authResp = E2eSupport.sendAuthorization(
                pan, purchaseAmount, stan, E2eSupport.nextTerminalId());
        assertEquals(authResp.getStatusCode(), 200);
        assertEquals(authResp.jsonPath().getString("status"), "APPROVED");
        String rrn = authResp.jsonPath().getString("rrn");
        assertNotNull(rrn);

        Response rollbackResp = E2eSupport.sendRollback(pan, rrn, purchaseAmount);

        assertEquals(rollbackResp.getStatusCode(), 200,
                "First rollback must succeed with HTTP 200");
        BigDecimal returnedBalance = new BigDecimal(rollbackResp.jsonPath().getString("availableBalance"));
        assertEquals(returnedBalance.compareTo(initialBalance), 0,
                "Rollback response must show restored balance");

        assertEquals(E2eSupport.getCardBalanceViaGateway(pan).compareTo(initialBalance), 0);
        assertEquals(E2eSupport.queryDbCardBalance(pan).compareTo(initialBalance), 0);

        Map<String, Object> reservation = E2eSupport.queryDbReservation(pan, rrn);
        assertNotNull(reservation);
        assertEquals(reservation.get("status"), "ROLLED_BACK",
                "Reservation status must become ROLLED_BACK");
        assertEquals(E2eSupport.queryDbRollbackCount(pan, rrn), 1,
                "reservation_rollbacks must contain 1 row for (pan, rrn)");

        Response duplicateRollback = E2eSupport.sendRollback(pan, rrn, purchaseAmount);
        assertEquals(duplicateRollback.getStatusCode(), 409,
                "Duplicate rollback for the same RRN must return 409 Conflict");
        assertEquals(E2eSupport.getCardBalanceViaGateway(pan).compareTo(initialBalance), 0,
                "Duplicate rollback must not refund money twice");
        assertEquals(E2eSupport.queryDbCardBalance(pan).compareTo(initialBalance), 0);
        assertEquals(E2eSupport.queryDbRollbackCount(pan, rrn), 1,
                "Duplicate rollback must not create a second rollback row");

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    Map<String, Object> tx = E2eSupport.findLoggedTransactionByStan(stan, pan);
                    assertNotNull(tx, "Original transaction must appear in Logger search");
                });

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .until(() -> E2eSupport.notificationExistsForPanAndType(pan, "CardServiceRollbackEvent"));
        assertTrue(E2eSupport.queryDbOutboxCount(pan, "CardServiceRollbackEvent") >= 1,
                "Outbox must record CardServiceRollbackEvent");
    }

    @Test(description = "SC-005: Технический сценарий (DLQ) — poison message попадает в transaction-log-dlq, валидная транзакция логируется")
    public void sc005_poisonMessageRoutedToDlqAndSubsequentValidTransactionLogged() throws Exception {
        String marker = "e2e-poison-" + UUID.randomUUID();
        String brokenPayload = "{\"id\":\"" + marker + "\",\"amount\":";

        E2eSupport.publishPoisonToTransactionsExchange(brokenPayload);

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .until(() -> E2eSupport.dlqContainsMarker(marker));

        BigDecimal initialBalance = new BigDecimal("80000");
        BigDecimal purchaseAmount = new BigDecimal("10000");
        String pan = E2eSupport.createCard(initialBalance, new BigDecimal("80000"), new BigDecimal("300000"));
        String stan = E2eSupport.nextStan();

        Response authResp = E2eSupport.sendAuthorization(
                pan, purchaseAmount, stan, E2eSupport.nextTerminalId());

        assertEquals(authResp.getStatusCode(), 200);
        assertEquals(authResp.jsonPath().getString("status"), "APPROVED");
        assertEquals(authResp.jsonPath().getString("responseCode"), "00");
        String rrn = authResp.jsonPath().getString("rrn");
        assertNotNull(rrn);

        BigDecimal expectedBalance = initialBalance.subtract(purchaseAmount);
        assertEquals(E2eSupport.getCardBalanceViaGateway(pan).compareTo(expectedBalance), 0);
        assertEquals(E2eSupport.queryDbCardBalance(pan).compareTo(expectedBalance), 0);

        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    Map<String, Object> tx = E2eSupport.findLoggedTransactionByStan(stan, pan);
                    assertNotNull(tx,
                            "Valid transaction must be stored by Transaction Logger after poison message");
                    assertEquals(tx.get("rrn"), rrn);
                });
    }
}
