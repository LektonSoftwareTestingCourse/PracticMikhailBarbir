# Отчёт по практике 6: Интеграционное тестирование СМП с PostgreSQL и RabbitMQ в Testcontainers

## 1. Граница уровней: unit vs интеграционные тесты

### Что осталось в unit-тестах, а что перенесено в интеграционные (практика 6)

| Уровень | Класс / область | Что проверяется | Зависимости |
|---|---|---|---|
| **Unit** | `CardServiceImplTest` (`card-management`) | Бизнес-логика сервиса: смена статусов, расчёт резерва и отката, обработка `CardNotFoundException`, вызовы `EventNotifier` | Моки `CardRepository`, `ReservationRepository`, `TransactionRunner` (Mockito) |
| **Unit** | `AuthServiceImplTest` (`authorization`) | Приоритет проверок (статус → срок → баланс → лимиты), pairwise-комбинации отказов, расчёт кодов ответа ISO 8583 | Моки `LimitUsageRepository`, `CardManagementClient`, `BinLookupClient` (Mockito) |
| **Unit** | `RouteServiceTest`, `RoutingServiceTest`, `AuthorizationClientTest`, `AuthorizationRequestNormalizerTest`, `RouteControllerTest` (`switch`) | Нормализация запроса, BIN-маршрутизация, retry/circuit-breaker, откат при отказе логирования | Моки `AuthorizationClient`, `AcquiringFeeClient`, `LoggerClient` |
| **Интеграционный** | `CardRepositoryIT` (`card-management`) | Маппинг `@Entity` + MapStruct, round-trip, реальные миграции Flyway `V5.1`–`V5.8`, частичный уникальный индекс `uk_cards_pan` | Реальный `postgres:16-alpine` (Testcontainers) |
| **Интеграционный** | `LimitUsageRepositoryIT` (`authorization`) | Реальный нативный PostgreSQL-запрос `upsertLimitUsage`, атомарность накопления и проверка дневного/месячного лимита в `WHERE` | Реальный `postgres:16-alpine` (Testcontainers) |
| **Интеграционный** | `TransactionLogDlqIT` (`transaction-logger`) | Поведение Spring AMQP + RabbitMQ при битом JSON (отбраковка на 1-й доставке → `transaction-log-dlq`), сохранность основного потока | Реальные `postgres:16-alpine` и `rabbitmq:3.13-management` (Testcontainers) |
| **Интеграционный** | `TransactionChainIT` (`integration-tests`) | Сквозной проход `Switch → Authorization → Card Management → RabbitMQ → Transaction Logger` с проверкой состояния БД всех трёх сервисов | Контейнеры 4 сервисов + `postgres:16-alpine` + `rabbitmq:3.13-management` + WireMock-стабы для `bin-lookup` и `merchant-acquirer` |

### Ключевой пример: `LimitUsageRepository.upsertLimitUsage`

В практике 4 (`AuthServiceImplTest`) метод `limitUsageRepository.upsertLimitUsage(...)` подменялся заглушкой Mockito (`when(...).thenReturn(1)` / `thenReturn(0)`). Это позволяло быстро проверить ветвление в `AuthServiceImpl` (коды `00` и `61`), но оставляло непроверенной саму логику SQL-запроса:
- синтаксис PostgreSQL - специфичных конструкций (`gen_random_uuid()`, `DATE_TRUNC('month', CAST(:date AS date))`, `ON CONFLICT (pan, usage_date) DO UPDATE`);
- корректность вычисления `monthly_amount` при первой записи на новую дату месяца по последнему значению за текущий месяц;
- атомарную проверку обоих условий `WHERE limit_usage.daily_amount + :amount <= :dailyLimit AND limit_usage.monthly_amount + :amount <= :monthlyLimit` при конфликте по `(pan, usage_date)`;
- совместимость JPA-сущности `LimitUsage` (создаваемой Hibernate) с возвращаемыми типами и ограничениями.

## 2. Persistence-checklist

| Категория | Что проверено | Тестовый класс и метод |
|---|---|---|
| **Round-trip** | Сохранение и чтение всех полей `Card` (UUID, PAN, BIN, `YearMonth` ↔ `MMyy` через `CardExpiryDateMapper`, `CardStatus`, `BigDecimal` лимиты/баланс, `issuerId`) | `CardRepositoryIT#shouldCreateAndFindCardRoundTrip` |
| **Round-trip** | Запись и чтение агрегированных лимитов `LimitUsage` (`pan`, `usage_date`, `daily_amount`, `monthly_amount`) | `LimitUsageRepositoryIT#shouldCreateRecordOnFirstUpsert` |
| **Round-trip** | Сохранение и чтение `Transaction` (включая `acquiring_fee`, `auth_code`, `status`, `rrn`, `stan`) после прохода через RabbitMQ | `TransactionLogDlqIT#shouldRoutePoisonMessageToDlqAndProcessSubsequentValidMessage`, `TransactionChainIT#shouldRouteApprovedTransactionEndToEndAndPersistTracesInAllServices` |
| **Ограничения целостности** | Уникальный частичный индекс `uk_cards_pan`: дубликат `ACTIVE`-карты выбрасывает `PanCollisionException`, а создание карты с PAN `DELETED`-карты (скрытой `@SQLRestriction("status <> 'DELETED'")`) разрешено | `CardRepositoryIT#shouldThrowPanCollisionExceptionWhenDuplicateActivePanCreated`, `CardRepositoryIT#shouldAllowReusingPanWhenPreviousCardIsDeleted` |
| **Ограничения целостности** | Составной уникальный ключ `(pan, usage_date)` в `limit_usage`: повторный upsert не создаёт вторую строку, а атомарно наращивает `daily_amount` и `monthly_amount` | `LimitUsageRepositoryIT#shouldAccumulateAtomicallyWithoutDuplicatesOnRepeatedUpsert` |
| **Миграции на чистой БД** | Применение всех миграций `V5.1`–`V5.8` на пустом контейнере `postgres:16-alpine` при `ddl-auto=validate` и проверка определения `uk_cards_pan` в `pg_indexes` | `CardRepositoryIT#shouldApplyAllFlywayMigrationsIncludingPartialUniqueIndex` |
| **Миграции на чистой БД** | Применение `V1`–`V2` (`transaction-logger` при `ddl-auto=validate`), `V3.1` (`authorization`) и `V5.1`–`V5.8` (`card-management`) при старте контейнеров в сквозном стенде | `TransactionLogDlqIT`, `TransactionChainIT` |
| **Диалектные запросы** | Нативный PostgreSQL `INSERT ... ON CONFLICT (pan, usage_date) DO UPDATE ... WHERE ...` с `gen_random_uuid()` и `DATE_TRUNC('month', CAST(:date AS date))`, проверка граничных значений дневного и месячного лимитов | `LimitUsageRepositoryIT#shouldRejectUpsertExceedingDailyLimitAndAllowExactBoundary`, `LimitUsageRepositoryIT#shouldRejectUpsertExceedingMonthlyLimitAcrossDaysInSameMonth` |
| **Транзакционность** | Отключён rollback тестовых методов (`@Transactional(propagation = Propagation.NOT_SUPPORTED)`), Arrange / Act / Assert выполняются в отдельных транзакциях (`SimpleJpaRepository` / `TransactionTemplate`) | `CardRepositoryIT`, `LimitUsageRepositoryIT` |

---

## 3. Стратегия изоляции

1. **Жизненный цикл контейнеров:** в каждом `*IT`-классе используется статическое поле `@Container` (один набор контейнеров на класс: `postgres:16-alpine`, `rabbitmq:3.13-management`, а в `TransactionChainIT` — контейнеры сервисов `eclipse-temurin:21-jre-alpine` в общей сети `Network`). Это исключает повторный запуск контейнеров на каждый тестовый метод и избегает скрытого разделяемого состояния между разными тестовыми классами.
2. **Очистка состояния в `@BeforeEach`:**
   - **PostgreSQL:** `TRUNCATE TABLE ... RESTART IDENTITY CASCADE` перед каждым тестом (в `CardRepositoryIT`, `LimitUsageRepositoryIT`, `TransactionLogDlqIT` и `TransactionChainIT`). В `TransactionChainIT` таблица-справочник `bin_issuers` (заполняемая миграцией `V5.2`) не очищается, чтобы не ломать валидацию BIN при создании карт через API.
   - **RabbitMQ:** принудительная очистка очередей `amqpAdmin.purgeQueue(..., false)` в `@BeforeEach` для основной очереди `transaction-log` и DLQ `transaction-log-dlq` (а в `TransactionChainIT` также для `card-notifications` и `card-notifications-dlq`).
   - **WireMock:** `WIRE_MOCK.resetAll()` в `@BeforeEach` сбрасывает все стабы и журнал запросов между тестами.
3. **Уникальные бизнес-ключи:** каждый тест генерирует собственные идентификаторы с помощью потокобезопасных счётчиков `AtomicLong` / `AtomicInteger` (`uniquePan()`, `STAN_SEQ`) и случайных `UUID` (`Card.id`, `TransactionRequest.id`), исключая коллизии по уникальным индексам и при повторных прогонах.
4. **Правило трёх транзакций и Awaitility:**
   - В `@DataJpaTest`-тестах установлено `@Transactional(propagation = Propagation.NOT_SUPPORTED)`, чтобы Spring не оборачивал тест в единую откатываемую транзакцию и не скрывал реальные SQL-коммиты, ограничения БД и проблемы кеша первого уровня.
   - Все асинхронные проверки (попадание poison message в `transaction-log-dlq`, обработка следующего валидного сообщения в `TransactionLogDlqIT`, появление записи транзакции в БД Transaction Logger в `TransactionChainIT`) выполняются через `Awaitility` (`await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(...)`) без `Thread.sleep`.
   - Для задания 4 учтены обе особенности топологии: DLX `smp.transactions.dlx` и DLQ `transaction-log-dlq` (с TTL 60 с) декларированы явно в `@TestConfiguration` `TransactionLogDlqIT` (т.к. в продакшн-коде они объявлены на стороне `switch`), а проверка DLQ выполняется немедленно после публикации poison message до истечения 60-секундного TTL. Также выставлено системное свойство `spring.amqp.deserialization.trust.all=true` для `SimpleMessageConverter`.

---

## 4. Сквозная цепочка задания 3 (диаграмма и контракт)

```mermaid
flowchart LR
    Test["TransactionChainIT\n(REST Assured + JDBC + Awaitility)"]
    WM["WireMockServer\n(host.testcontainers.internal)"]

    subgraph Managed ["Managed-зависимости (Docker / Testcontainers)"]
        SW["Switch\n(:8080)"]
        AU["Authorization\n(:8080)"]
        CM["Card Management\n(:8080)"]
        TL["Transaction Logger\n(:8080)"]
        PG[("PostgreSQL 16\n(postgres:5432)")]
        RMQ[("RabbitMQ 3.13\n(rabbitmq:5672)")]
    end

    Test -->|"1. POST /api/cards"| CM
    Test -->|"2. POST /api/internal/route"| SW
    SW -->|"3. POST /api/internal/authorize"| AU
    AU -->|"4. GET /api/cards/{pan}"| CM
    AU -->|"5. GET /api/bin/400000 [unmanaged stub]"| WM
    AU -->|"6. upsertLimitUsage (SQL)"| PG
    AU -->|"7. POST /api/cards/{pan}/reserve"| CM
    CM -->|"8. cards + reservations"| PG
    SW -->|"9. POST /api/simulator/merchant/fee [unmanaged stub]"| WM
    SW -->|"10. smp.transactions / transaction.log"| RMQ
    RMQ -->|"11. @RabbitListener (transaction-log)"| TL
    TL -->|"12. INSERT transactions"| PG
    Test -.->|"13. JDBC + Awaitility\n(cards, reservations, limit_usage, transactions)"| PG
```
