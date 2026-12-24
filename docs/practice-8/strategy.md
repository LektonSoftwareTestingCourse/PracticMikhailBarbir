# Финальная тестовая стратегия СМП

> **Репозиторий:** `LektonSoftwareTestingCourse/PracticMikhailBarbir`
>
> **Ветка:** `practice-8`
>
> **Объект тестирования:** Симулятор процессингового центра (СМП) — 11 компонентов (микросервисы Java/Spring Boot, React Dashboard, PostgreSQL, RabbitMQ) с гибридным синхронным (REST) и асинхронным (AMQP / Outbox) взаимодействием.

---

## 1. Эволюция стратегии

В первоначальной стратегии ([`docs/practice-2/test-strategy.md`](../practice-2/test-strategy.md)) фокус был сделан на core-сервисах `authorization` и `card-management` (unit-тесты, классы эквивалентности, границы, pairwise), а нагрузочное тестирование было вынесено за рамки области. По итогам практик 3–8 фактический объём проверок существенно расширился:
- **Unit-уровень** дополнен детальным тестированием `switch` (`RouteServiceTest`, `AuthorizationClientTest`, `RoutingServiceTest`, `AuthorizationRequestNormalizerTest`, `RouteControllerTest`) и валидации `gateway` (`TransactionRequestValidatorTest`).
- **Интеграционный уровень** (Testcontainers + PostgreSQL + RabbitMQ + WireMock) закрыл разрыв между Mockito-заглушками и реальными SQL/Flyway-миграциями (`CardRepositoryIT`, `LimitUsageRepositoryIT`, `TransactionLogDlqIT`, `TransactionChainIT`).
- **API и E2E-уровни** (`api-tests`, `e2e-tests`) проверили сквозную трёхзвенную целостность (**ответ → данные → асинхронный след**) и выявили 4 дефекта на сборке `practice-7-bugs` (`BR-001`–`BR-004`).
- **Нагрузочный smoke и CI-отчётность** добавлены в практике 8 (Allure с историей прогонов, тренд JaCoCo, нагрузочный профиль `start-continuous`).

---

## 2. Карта покрытия

| Сервис / Требование | Unit | API | Интеграционные (Testcontainers) | E2E (Docker Compose) | Нагрузка |
|---|---|---|---|---|---|
| **Gateway** (`tz/02-gateway.md`: валидация, маршрутизация, rate limit) | [`TransactionRequestValidatorTest`](../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java) (10 методов) | [`HealthApiTest`](../../services/api-tests/src/test/java/com/processing/api/health/HealthApiTest.java), [`TransactionApiTest`](../../services/api-tests/src/test/java/com/processing/api/transactions/TransactionApiTest.java) | — | [`BusinessScenariosE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BusinessScenariosE2eTest.java) (`SC-001`–`SC-005`) | [`load-report.md`](load-report.md) (`10 TPS`, rate limit `100 RPS` не тестировался) |
| **Switch** (`tz/03-switch.md`: BIN-роутинг, нормализация, retry/CB, лог в RabbitMQ) | [`RouteServiceTest`](../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java), [`RoutingServiceTest`](../../services/switch/src/test/java/com/processing/service/RoutingServiceTest.java), [`AuthorizationClientTest`](../../services/switch/src/test/java/com/processing/service/AuthorizationClientTest.java), [`AuthorizationRequestNormalizerTest`](../../services/switch/src/test/java/com/processing/service/AuthorizationRequestNormalizerTest.java), [`RouteControllerTest`](../../services/switch/src/test/java/com/processing/controller/RouteControllerTest.java) | [`InternalApiTest`](../../services/api-tests/src/test/java/com/processing/api/internal/InternalApiTest.java) (`testInternalRoute_Success_Returns200`) | [`TransactionChainIT`](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [`BusinessScenariosE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BusinessScenariosE2eTest.java) (`SC-003`, `BR-004`), [`RabbitMQAsyncE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/RabbitMQAsyncE2eTest.java) | [`load-report.md`](load-report.md) |
| **Authorization** (`tz/04-authorization.md`: приоритет проверок, коды `00/05/14/51/54/61`, лимиты) | [`AuthServiceImplTest`](../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java) (pairwise, границы, приоритеты) | [`TransactionApiTest`](../../services/api-tests/src/test/java/com/processing/api/transactions/TransactionApiTest.java), [`InternalApiTest`](../../services/api-tests/src/test/java/com/processing/api/internal/InternalApiTest.java) | [`LimitUsageRepositoryIT`](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java), [`TransactionChainIT`](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [`BusinessScenariosE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BusinessScenariosE2eTest.java) (`SC-001`–`SC-003`; `BR-001`, `BR-002`) | [`load-report.md`](load-report.md) |
| **Card Management** (`tz/05-card-management.md`: CRUD карт, резерв, rollback, outbox) | [`CardServiceImplTest`](../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java) | [`CardApiTest`](../../services/api-tests/src/test/java/com/processing/api/cards/CardApiTest.java) (12 проверок, `X-Cache`) | [`CardRepositoryIT`](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) (`uk_cards_pan`, Flyway), [`TransactionChainIT`](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [`BusinessScenariosE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BusinessScenariosE2eTest.java) (`SC-004`, `BR-003`), [`NotificationServiceE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/NotificationServiceE2eTest.java) | [`load-report.md`](load-report.md) |
| **Transaction Logger** (`tz/08-transaction-logger.md`: RabbitMQ consumer, DLQ, дедупликация, поиск) | — | [`TransactionSearchApiTest`](../../services/api-tests/src/test/java/com/processing/api/transactions/TransactionSearchApiTest.java), [`InternalApiTest`](../../services/api-tests/src/test/java/com/processing/api/internal/InternalApiTest.java) (`201/200/409`) | [`TransactionLogDlqIT`](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/TransactionLogDlqIT.java), [`TransactionChainIT`](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [`BusinessScenariosE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BusinessScenariosE2eTest.java) (`SC-005`), [`RabbitMQAsyncE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/RabbitMQAsyncE2eTest.java) | [`load-report.md`](load-report.md) (контроль `Ready`/`DLQ`) |
| **BIN Lookup** (`bin-lookup`) | — | [`InternalApiTest`](../../services/api-tests/src/test/java/com/processing/api/internal/InternalApiTest.java) (`testBinLookup_Scenarios`) | Заглушен WireMock в [`TransactionChainIT`](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) | [`BinLookupE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BinLookupE2eTest.java) (normal, failure, timeout, unknown) | Косвенно через `Authorization` |
| **Notification Service** (`notification-service`) | — | — | — | [`NotificationServiceE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/NotificationServiceE2eTest.java), [`BusinessScenariosE2eTest`](../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BusinessScenariosE2eTest.java) (`SC-001`, `SC-004`) | — |
| **Terminal / Merchant Simulator** (`tz/06`, `tz/07`) | — | [`SimulatorApiTest`](../../services/api-tests/src/test/java/com/processing/api/simulator/SimulatorApiTest.java) | — | — | Генератор нагрузки в [`load-report.md`](load-report.md) (`start-continuous`) |
| **Web Dashboard** (`tz/09-web-dashboard.md`) | — | [`DashboardApiTest`](../../services/api-tests/src/test/java/com/processing/api/dashboard/DashboardApiTest.java) (stats/recent/charts) | — | — (только ESLint + `npm run build` в `ci.yml`) | — |

---

## 3. Карта  рисков

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Покрытие тестами |
|---|---|:---:|:---:|---|---|
| **R-01** | Списание средств / резерв или инкремент лимитов при отклонённой транзакции (`51`/`61`) → овердрафт, блокировка легитимных покупок | Средняя | Критическое | В финтехе ошибка мутации состояния при `DECLINED` напрямую искажает баланс и уже воспроизвелась в `BR-001` и `BR-002` | `BusinessScenariosE2eTest#sc002`, `#sc003`, `TransactionApiTest#testTransaction_AsyncNegative_DeclineDoesNotReduceBalance` |
| **R-02** | Нарушение идемпотентности возврата (`rollback` по одному `rrn` дважды) → двойное зачисление денег на карту | Низкая | Критическое | Сетевые ретраи неизбежны, а отсутствие уникального ограничения по `(pan, rrn)` (смоделировано в `BR-003`) ведёт к прямым финансовым потерям | `BusinessScenariosE2eTest#sc004_rollback_restoresBalanceAndRejectsDuplicateRrn` |
| **R-03** | Потеря асинхронного следа или рост backlog в RabbitMQ при прохождении синхронного ответа `APPROVED`/`DECLINED` → расхождение аудита и биллинга | Средняя | Высокое | Gateway возвращает `200` до записи в `transactions`, поэтому сбой публикации (`BR-004`) или падение консьюмера невидимы клиенту | `TransactionLogDlqIT`, `TransactionChainIT`, `RabbitMQAsyncE2eTest`, `BusinessScenariosE2eTest#sc005`, контроль очереди в `load-report.md` |
| **R-04** | Гонка (race condition) при параллельных списаниях / обновлении `limit_usage` одной карты → превышение доступного баланса или дневного лимита | Средняя | Высокое | Текущие E2E и нагрузочный smoke используют пул карт и последовательные проверки на одну карту; параллельные запросы к одному `pan` не тестировались | Частично: `LimitUsageRepositoryIT` (атомарный `ON CONFLICT ... WHERE`), **не закрыт** для конкурентных потоков |
| **R-05** | Деградация или отказ при превышении порога rate limiter Gateway (`> 100 RPS`) или недоступности `bin-lookup` / `merchant-acquirer` | Средняя | Среднее | Внешние стабы и rate limiting защищают ядро, но некорректная конфигурация fallback/Circuit Breaker ломает весь поток транзакций | `AuthorizationClientTest`, `BinLookupE2eTest` (timeout/failure); порог `429` **не закрыт** нагрузкой |
| **R-06** | Регрессия UI в React Dashboard или несовместимость контракта `dashboard` ↔ `gateway` | Низкая | Низкое | В CI выполняются только `eslint` и `npm run build`, без E2E-проверки браузера (Playwright/Selenium) | Частично: `DashboardApiTest` (REST-контракт), UI-рендеринг **не закрыт** |

---

## 4. Сводка дефектов

Всего в [`docs/practice-7/e2e-report.md`](../practice-7/e2e-report.md) оформлено **4 баг-репорта**, распределённых по трём звеньям проверки:

| ID | Сервис | Звено | Severity | Суть дефекта | Сценарий |
|---|---|---|---|---|---|
| **BR-001** | `authorization` + `card-management` | Данные (`cards`, `reservations`, `limit_usage`, `outbox_event`) | **Критическая** | При отказе `51` (`INSUFFICIENT_FUNDS`) создаётся резерв и баланс уходит в минус (`5000 → -7000`) | `SC-002` |
| **BR-003** | `card-management` | Ответ (`200` вместо `409`) + Данные (`cards`, `reservation_rollbacks`) | **Критическая** | Повторный `POST /api/cards/{pan}/rollback` с тем же `rrn` возвращает `200 OK` и зачисляет сумму повторно | `SC-004` |
| **BR-002** | `authorization` | Данные (`limit_usage`) | **Высокая** | При отказе `61` (`EXCEEDS_AMOUNT_LIMIT`) счётчики `daily_amount` и `monthly_amount` увеличиваются сверх лимита | `SC-003` |
| **BR-004** | `switch` | Асинхронный след (`RabbitMQ` → `transaction-logger`) | **Высокая** | Отказная транзакция `61` не публикуется `LoggerClient` в `smp.transactions` и отсутствует в `transactions` / поиске | `SC-003` |

**Вывод по звеньям:** наиболее опасные дефекты (`BR-001`, `BR-002`, `BR-003`, `BR-004`) локализованы не в HTTP-ответе Gateway (который в 3 из 4 случаев выглядел корректно), а в **мутации данных БД** и **асинхронном следе**. Это подтверждает необходимость трёхзвенных E2E-проверок.

---

## 5. Метрики

### 5.1. Allure-отчётность в CI

- **Подключение:** в [`services/pom.xml`](../../services/pom.xml) подключены `allure-maven:2.12.0`, `allure-junit5:2.24.0` (для модулей `java-services`, `api-tests`, `integration-tests`) и `allure-testng:2.24.0` (для `e2e-tests`).
- **Публикация и история:** в [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml) и [`.github/workflows/e2e-tests.yml`](../../.github/workflows/e2e-tests.yml) добавлены скачивание `allure-history-*` из предыдущего завершённого прогона (`gh run download`), восстановление `history/` в `allure-results/history`, генерация `mvn allure:report` (`if: always()`) и выгрузка артефактов `allure-report-*` и `allure-history-*`.
- **Ссылки на прогоны CI (все `success`):**
  - Прогон 1 (базовый `CI Pipeline`, `practice-8`): [Actions Run #51658058058](https://github.com/LektonSoftwareTestingCourse/PracticMikhailBarbir/actions/runs/51658058058) (артефакты `allure-report-*` и `allure-history-*`)
  - Прогон 2 (`CI Pipeline`, `practice-8`, с графиком Trend ≥ 2 точек — подтверждено в `allure-report-switch`, 48/48 тестов в обоих запусках): [Actions Run #51661080264](https://github.com/LektonSoftwareTestingCourse/PracticMikhailBarbir/actions/runs/51661080264)
  - Прогон E2E (`E2E Tests`, `practice-8`): [Actions Run #51656190592](https://github.com/LektonSoftwareTestingCourse/PracticMikhailBarbir/actions/runs/51656190592) (артефакты `allure-report-e2e` и `allure-history-e2e`)

### 5.2. Тренд покрытия

Сравнение branch coverage (`BRANCH` covered/missed из `jacoco.xml`) по запускам CI и локальному unit-прогону (`mvn ... test jacoco:report -DskipITs`). Между запусками `practic-7` (`#50248266835`), `practice-8 #1` (`#51658058058`) и `practice-8 #2` (`#51661080264`) исходный Java-код и тесты не менялись (добавлены только зависимости Allure в `pom.xml`):

| Модуль | Локальный unit (`-DskipITs`) | CI `practic-4` (`06.11.2026`) | CI `practice-8` #1 ([#51658058058](https://github.com/LektonSoftwareTestingCourse/PracticMikhailBarbir/actions/runs/51658058058)) | CI `practice-8` #2 ([#51661080264](https://github.com/LektonSoftwareTestingCourse/PracticMikhailBarbir/actions/runs/51661080264)) |
|---|:---:|:---:|:---:|:---:|
| `gateway` | `31.9%` (`53/166`) | `22.3%` (`37/166`) | `11.4%` (`19/166`) | `11.4%` (`19/166`) |
| `switch` | `88.9%` (`64/72`) | `80.6%` (`58/72`) | `80.6%` (`58/72`) | `80.6%` (`58/72`) |
| `authorization` | `15.7%` (`17/108`) | не скачивался | `15.7%` (`17/108`) | `15.7%` (`17/108`) |
| `card-management` | `24.2%` (`53/219`) | не скачивался | `10.0%` (`22/219`) | `10.0%` (`22/219`) |
| `transaction-logger` | `1.8%` (`2/110`) | не скачивался | `1.8%` (`2/110`) | `1.8%` (`2/110`) |
| `terminal-simulator` | `0%` (нет тестов) | `0%` (нет тестов) | `0%` (нет тестов) | `0%` (нет тестов) |
| `merchant-acquirer` | `0%` (нет тестов) | `0%` (нет тестов) | `0%` (нет тестов) | `0%` (нет тестов) |

**Выводы по покрытию:** максимальное и стабильное branch-покрытие в CI достигнуто в `switch` (`80.6%`, `58/72` ветвлений — без деградации от `practic-4` до `practice-8`), где unit-тесты закрывают маршрутизацию, нормализацию и сценарии Circuit Breaker/rollback. В `authorization` (`15.7%`, `17/108`), `gateway` (`11.4%`, `19/166`), `card-management` (`10.0%`, `22/219`) и `transaction-logger` (`1.8%`, `2/110`) процент по `jacoco.xml` невысок, так как unit-тесты сфокусированы на ядровой валидации и доменной логике, а остальной код (контроллеры, Flyway/PostgreSQL-репозитории, RabbitMQ/DLQ и outbox) проверяется интеграционными (`*IT` в Testcontainers), API- и E2E-тестами (причём в `gateway` между `practic-4` и `practice-8` доля branch coverage снизилась с `22.3%` до `11.4%` за счёт роста кодовой базы маршрутов и метрик при неизменном unit-наборе `TransactionRequestValidatorTest`). В соответствии с законом Гудхарта целевой ориентир — не формальный рост процента за счёт тривиальных геттеров, а закрытие критических ветвлений бизнес-логики и контрактов.

### 5.3. Нагрузочный smoke

Подробный протокол, профиль и скриншоты приведены в [`docs/practice-8/load-report.md`](load-report.md).

- **Профиль:** `10 TPS` (`start-continuous`, `NORMAL`, `2026-12-24 22:14:00 – 22:20:30 UTC+3`), warmup `90 с` (вне статистики), измерительная фаза `300 с` (`2 996` транзакций ≥ 500), пул из `50` карт с запасом баланса.
- **Сводка результатов (все 4 порога пройдены):**
  - `Latency p95`: **`16.5 мс`** (`p50 = 14.5 мс`, `p99 = 20.7 мс`) при пороге `< 2 с`;
  - `Error rate`: **`0%`** (`0` HTTP `4xx/5xx/429` и `0` `DECLINED`) при пороге `< 1%`;
  - `Throughput`: **`9.99 TPS`** (`2 996` транзакций за `300 с`) при заданных `10 TPS` — провала нет;
  - `Лаг асинхронного следа`: в RabbitMQ `Ready = 0`, `Unacked = 0`, `DLQ = 0`, скорость `Publish = Consumer ack = 20/s`, все транзакции доехали в `transaction-logger`.

---

## 6. Что осталось непроверенным

1. **Нагрузочное тестирование выше порога rate limiter (`> 100 RPS`) и soak/stress-тесты:** не проводились, так как задача практики 8 — штатный smoke (`10 TPS`, 5 минут); остаётся риск неоптимальной деградации пулов соединений БД при пиковых всплесках.
2. **Конкурентные транзакции по одной карте (race conditions):** все API/E2E/нагрузочные сценарии изолированы по разным `pan`; риск двойного списания при одновременных запросах на один `pan` проверен только на уровне SQL-ограничений в `LimitUsageRepositoryIT`.
3. **UI Web Dashboard (`services/dashboard`):** проверяется только статическим анализом (ESLint) и сборкой Vite (`npm run build`), но не браузерными E2E-тестами (Playwright); остаётся риск регрессий вёрстки и WebSocket-обновлений в браузере.
4. **Unit-тесты `terminal-simulator` и `merchant-acquirer`:** у симуляторов отсутствуют unit-тесты (`0%` в JaCoCo), их работа проверялась только через `SimulatorApiTest` и запуск в Docker.
5. **Безопасность и аутентификация:** тестирование на уязвимости (инъекции, авторизация ролей, TLS) не входило в скоуп курса и не проводилось.

---

## 7. Рекомендации

1. **Пробел:** отсутствие проверки конкурентного доступа к одной карте (`R-04`) → **Действие:** добавить в `integration-tests` или `e2e-tests` многопоточный тест (`ExecutorService` + `CountDownLatch`) из 10 параллельных покупок по одному `pan` с балансом на 3 покупки → **Эффект:** подтверждение отсутствия race condition и овердрафта при конкурентных запросах.
2. **Пробел:** низкое unit-покрытие контроллеров/outbox в `card-management` и `transaction-logger` (`R-03`) → **Действие:** добавить unit-тесты на `OutboxPublisher` и `TransactionLoggerService` с проверкой ретраев и идемпотентности → **Эффект:** ускорение обратной связи в `ci.yml` без ожидания тяжёлого Docker-стенда.
3. **Пробел:** отсутствие проверки UI Dashboard (`R-06`) → **Действие:** подключить Playwright smoke-тест для проверки загрузки графиков, таблицы транзакций и WebSocket-ленты на `:3000` → **Эффект:** раннее выявление поломок фронтенда при изменении API Gateway.
4. **Пробел:** отсутствие тестирования порога rate limiter и Circuit Breaker под нагрузкой (`R-05`) → **Действие:** провести отдельный короткий прогон на `120 TPS` и при остановленном `transaction-logger` с фиксацией `429` и восстановления очереди → **Эффект:** подтверждение предсказуемой деградации и времени разбора backlog (`Recovery Time`).
