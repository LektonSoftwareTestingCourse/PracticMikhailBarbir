# E2E-отчёт: СМП

## 1. Summary

| Всего сценариев | Пройдено (обычная сборка) | Упало (сборка с дефектами) | Оформлено баг-репортов |
|:---:|:---:|:---:|:---:|
| 5 (`SC-001`–`SC-005`, в составе полного набора из 13 E2E-тестов модуля `e2e-tests`) | 5 / 5 (13 / 13 по всему модулю `e2e-tests` в 2 прогонах подряд) | 3 сценария (`SC-002`, `SC-003`, `SC-004`), выявлено 4 дефекта (`BR-001`–`BR-004`) | 4 (`BR-001`–`BR-004`) |

- **Модуль тестов:** `services/e2e-tests` (`BusinessScenariosE2eTest.java`, `E2eSupport.java`).
- **CI workflow:** `.github/workflows/e2e-tests.yml` (джоб `e2e-tests` на `ubuntu-latest`, JDK 21, `docker compose up -d`, ожидание готовности через `curl --retry ...` по `/health` и `/actuator/health` без `sleep`, проверка Checkstyle и запуск `mvn -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false`).
- **Изоляция и ожидания:** каждый сценарий создаёт собственную карту через `POST /api/cards` и генерирует уникальные `stan` и `terminalId`; все асинхронные проверки выполнены через `Awaitility`, `Thread.sleep` отсутствует.

---

## 2. Сценарии

Все 5 обязательных сквозных сценариев проходят через Gateway (`http://localhost:8080`) и проверяют три звена: **ответ**, **данные** (API + PostgreSQL) и **асинхронный след** (Transaction Logger, `outbox_event`, Notification Service, RabbitMQ DLQ).

### SC-001: Покупка APPROVED

- **Метод:** `BusinessScenariosE2eTest#sc001_purchaseApproved_updatesStateAndPersistsAsyncTrace`
- **Шаги:**
  1. Создать карту через `POST /api/cards` (`initialBalance=100000`, `dailyLimit=150000`, `monthlyLimit=500000`).
  2. Отправить `POST /api/transactions` на сумму `25000` с уникальными `stan` и `terminalId`.
- **Три звена проверки:**
  1. **Ответ:** HTTP `200`, `status="APPROVED"`, `responseCode="00"`, `rrn` (12 символов), `authCode` (6 символов).
  2. **Данные:** `GET /api/cards/{pan}` и `cards.available_balance` равны `75000`; в `reservations` создана запись `RESERVED` на `25000` по `(pan, rrn)`; в `limit_usage` за текущую дату `daily_amount=25000`, `monthly_amount=25000`.
  3. **Асинхронный след:** через `Awaitility` запись появляется в `GET /api/transactions/search` и таблице `transactions` (`status="APPROVED"`, совпадение `rrn`, `stan`, `authCode`); событие `CardServiceReserveEvent` зафиксировано в `outbox_event` и доставлено в `notification-service` (`GET /api/notifications`).
- **Результат:** `PASS` (обычная сборка) / `PASS` (сборка `practice-7-bugs`).

### SC-002: Отказ `51` (недостаточно средств)

- **Метод:** `BusinessScenariosE2eTest#sc002_insufficientFunds_declinesWith51AndLeavesStateUnchanged`
- **Шаги:**
  1. Зафиксировать исходное `totalElements` в `GET /api/notifications` и создать карту с `initialBalance=5000`, `dailyLimit=100000`, `monthlyLimit=500000`.
  2. Отправить `POST /api/transactions` на сумму `12000`.
- **Три звена проверки:**
  1. **Ответ:** HTTP `200`, `status="DECLINED"`, `responseCode="51"`, `declineReason="INSUFFICIENT_FUNDS"`.
  2. **Данные:** `GET /api/cards/{pan}` и `cards.available_balance` остались `5000`; записей в `reservations` по `pan` нет (`0`); запись в `limit_usage` на дату операции отсутствует (`null`).
  3. **Асинхронный след:** отказная транзакция (`status="DECLINED"`, `declineReason="INSUFFICIENT_FUNDS"`) доехала до `GET /api/transactions/search` и таблицы `transactions`; `CardServiceReserveEvent` в `outbox_event` отсутствует (`0`), уведомление о создании карты доставлено в `notification-service`.
- **Результат:** `PASS` (обычная сборка) / `FAIL` (сборка `practice-7-bugs` — см. `BR-001`).

### SC-003: Отказ `61` (превышен лимит)

- **Метод:** `BusinessScenariosE2eTest#sc003_exceedsDailyLimit_declinesWith61WithoutMutatingBalanceOrLimits`
- **Шаги:**
  1. Создать карту с `initialBalance=100000`, `dailyLimit=30000`, `monthlyLimit=200000`.
  2. Отправить первую покупку на `20000` (`stan1`) и убедиться в `APPROVED` / `00`.
  3. Отправить вторую покупку на `15000` (`stan2`, сумма за день `35000 > 30000`).
- **Три звена проверки:**
  1. **Ответ:** HTTP `200`, `status="DECLINED"`, `responseCode="61"`, `declineReason="EXCEEDS_AMOUNT_LIMIT"`.
  2. **Данные:** баланс карты остался `80000`; в `reservations` ровно `1` запись (только от первой покупки); в `limit_usage` счётчики `daily_amount` и `monthly_amount` остались равными `20000`.
  3. **Асинхронный след:** отказная транзакция `stan2` (`status="DECLINED"`, `declineReason="EXCEEDS_AMOUNT_LIMIT"`) найдена через `GET /api/transactions/search` и в таблице `transactions`.
- **Результат:** `PASS` (обычная сборка) / `FAIL` (сборка `practice-7-bugs` — см. `BR-002` и `BR-004`).

### SC-004: Возврат (`POST /api/cards/{pan}/rollback`)

- **Метод:** `BusinessScenariosE2eTest#sc004_rollback_restoresBalanceAndRejectsDuplicateRrn`
- **Шаги:**
  1. Создать карту с `initialBalance=100000`, `dailyLimit=100000`, `monthlyLimit=500000` и провести покупку `APPROVED` на `30000` (получить `rrn`).
  2. Выполнить первый возврат `POST /api/cards/{pan}/rollback` с телом `{"rrn": rrn, "pan": pan, "amount": 30000}`.
  3. Выполнить повторный возврат `POST /api/cards/{pan}/rollback` с тем же `rrn` и суммой.
- **Три звена проверки:**
  1. **Ответ:** первый вызов возвращает HTTP `200` с `availableBalance=100000`; повторный вызов с тем же `rrn` возвращает HTTP `409` Conflict.
  2. **Данные:** баланс в `GET /api/cards/{pan}` и БД `cards` восстановлен до `100000` и не увеличился при повторе; `reservations.status = "ROLLED_BACK"`; в `reservation_rollbacks` ровно `1` запись по `(pan, rrn)`.
  3. **Асинхронный след:** исходная покупка сохранена в Logger; событие `CardServiceRollbackEvent` зафиксировано в `outbox_event` и доставлено в `notification-service` (`GET /api/notifications`).
- **Результат:** `PASS` (обычная сборка) / `FAIL` (сборка `practice-7-bugs` — см. `BR-003`).

### SC-005: Технический сценарий (сообщение в DLQ и устойчивость потребителя)

- **Метод:** `BusinessScenariosE2eTest#sc005_poisonMessageRoutedToDlqAndSubsequentValidTransactionLogged`
- **Шаги:**
  1. Опубликовать невалидный JSON (`poison message`) с уникальным маркером в exchange `smp.transactions` с `routing_key="transaction.log"` через RabbitMQ Management HTTP API.
  2. Дождаться попадания сообщения в dead-letter очередь `transaction-log-dlq`.
  3. Создать новую карту (`initialBalance=80000`) и отправить валидную покупку `POST /api/transactions` на `10000` через Gateway.
- **Три звена проверки:**
  1. **Ответ:** на валидную транзакцию Gateway возвращает HTTP `200`, `status="APPROVED"`, `responseCode="00"`, `rrn`.
  2. **Данные:** баланс карты уменьшился до `70000` (подтверждено по `GET /api/cards/{pan}` и в БД `cards`).
  3. **Асинхронный след:** `poison message` с уникальным маркером обнаружено в `transaction-log-dlq`, при этом consumer `transaction-logger` не остановился и сохранил последующую валидную транзакцию (проверено через `GET /api/transactions/search`).
- **Результат:** `PASS` (обычная сборка) / `PASS` (сборка `practice-7-bugs`).

---

## 3. Прогон против сборки с дефектами

Сборка `practice-7-bugs` запускалась по инструкции:

```bash
docker compose down -v
docker compose -f docker-compose.yaml -f docker-compose.practice-7-bugs.yml up -d
mvn -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false
```

По завершении разбора выполнен возврат на обычную сборку (`docker compose down -v && docker compose up -d`) и повторный прогон `e2e-tests` (13/13 PASS).

| Проверка | Сценарий | Звено | Ожидали | Получили |
|---|---|---|---|---|
| Покупка сверх баланса (`amount=12000 > availableBalance=5000`) | `SC-002` | Данные (БД и `GET /api/cards/{pan}`) | Баланс остаётся `5000`, запись в `reservations` и `limit_usage` не создаётся | После ответа `DECLINED` (`51`) баланс стал `-7000`, создана запись `reservations` (`RESERVED`, `12000`) и `limit_usage` (`12000.00`), в `outbox_event` и `card_notifications` ушёл `CardServiceReserveEvent` (`BR-001`) |
| Покупка сверх дневного лимита (`20000 + 15000 > dailyLimit=30000`) | `SC-003` | Данные (`limit_usage`) | Счётчики `daily_amount` и `monthly_amount` остаются `20000.00` | После ответа `DECLINED` (`61`) значения `limit_usage.daily_amount` и `monthly_amount` выросли до `35000.00` сверх `daily_limit=30000` (`BR-002`) |
| Покупка сверх дневного лимита (`responseCode=61`) | `SC-003` | Асинхронный след (`Switch` → RabbitMQ → Logger) | Отказная транзакция `61` публикуется в `smp.transactions` и появляется в `transactions` / `/api/transactions/search` | В логах `smp-switch` нет публикации `LoggerClient`, в БД `transactions` и в `/api/transactions/search?pan=...` отказная транзакция `61` отсутствует (`BR-004`) |
| Повторный возврат с тем же `rrn` | `SC-004` | Ответ + Данные (`cards`, `reservation_rollbacks`) | HTTP `409 Conflict`, баланс остаётся `100000`, в `reservation_rollbacks` остаётся `1` запись | HTTP `200 OK`, баланс увеличился до `130000` (двойной возврат `30000`), в `reservation_rollbacks` созданы `2` строки с одинаковым `(pan, rrn)`, отправлен второй `CardServiceRollbackEvent` (`BR-003`) |

---

## 4. Баг-репорты

### BR-001: Authorization и Card Management при отказе `51` (`INSUFFICIENT_FUNDS`) списывают средства в резерв и уводят баланс карты в минус

- **Шаги.**
  1. Поднять стенд `practice-7-bugs` с очищенным volume (`docker compose down -v`), дождаться готовности всех сервисов.
  2. Создать карту `ACTIVE` через `POST http://localhost:8080/api/cards`: `{"bin":"400000","cardholderName":"REPRO ONE","currencyCode":"643","dailyLimit":100000,"monthlyLimit":500000,"initialBalance":5000}` (зафиксировать `pan`, например `4000006133695717`).
  3. Отправить `POST http://localhost:8080/api/transactions` на сумму `12000` (`stan`: `"910001"`, `terminalId`: `"TRM91001"`, `pan`: `"4000006133695717"`, `mti`: `"0100"`, `processingCode`: `"000000"`, `currencyCode`: `"643"`, `merchantId`: `"MERCH0000000001"`, `mcc`: `"5411"`, `acquirerId`: `"ACQ001"`).
  4. Проверить ответ Gateway, затем запросить `GET /api/cards/4000006133695717` и состояние таблиц `cards`, `reservations`, `limit_usage`, `transactions`, `outbox_event`, `card_notifications`.
- **Ожидалось:** согласно `tz/04-authorization.md` (раздел 2, шаг 6–7) и `docs/api-spec.md` (раздел 3), при `amount > availableBalance` транзакция отклоняется с `status="DECLINED"`, `responseCode="51"`, `declineReason="INSUFFICIENT_FUNDS"` без вызова резервирования; `availableBalance` остаётся `5000`, записи в `reservations` и `limit_usage` не создаются.
- **Получено:** Gateway вернул HTTP `200` с `status="DECLINED"`, `responseCode="51"`, `declineReason="INSUFFICIENT_FUNDS"`, `rrn=null`, `authCode=null`. При этом `GET /api/cards/{pan}` и таблица `cards` показали `availableBalance = -7000`; в `reservations` создана запись со статусом `RESERVED` на `12000`; в `limit_usage` записано `daily_amount = 12000.00`, `monthly_amount = 12000.00`; в `outbox_event` и `card_notifications` появилось событие `CardServiceReserveEvent`.
- **Доказательства:**
  - Тело ответа `POST /api/transactions` (`STAN 910001`, `PAN 4000006133695717`):
    `{"mti":"0100","stan":"910001","rrn":null,"authCode":null,"responseCode":"51","status":"DECLINED","declineReason":"INSUFFICIENT_FUNDS","processingTimeMs":23}`
  - Ответ `GET /api/cards/4000006133695717` и таблица `cards`: `available_balance = -7000` (также для `4000008682796292` / `STAN 910002` и `4000002882088170` / `STAN 910003` — во всех трёх прогонах `-7000`).
  - Таблица `reservations`: `4000006133695717 | 635100000007 | 12000 | RESERVED`.
  - Таблица `limit_usage`: `4000006133695717 | 2026-12-17 | 12000.00 | 12000.00`.
  - Таблица `transactions`: `910001 | NULL | 4000006133695717 | 12000 | DECLINED | INSUFFICIENT_FUNDS`.
  - `outbox_event` (`PROCESSED`) и `card_notifications`: `CardServiceReserveEvent` `{"pan": "4000006133695717", "rrn": "635100000007", "amount": 12000}`.
- **Severity:** критическая (при отклонении операции клиент получает отказ `51`, логгер фиксирует `DECLINED`, но деньги реально списаны в резерв, баланс уходит в овердрафт, а в системе нет коррелированного `rrn` в логгере). | **Priority:** высокий (блокер релиза: прямая потеря целостности баланса и расхождение между ответом клиенту и финансовыми данными).
- **Связи:** требование `tz/04-authorization.md` (раздел 2, шаги 6–7), сценарий `SC-002`.
- **Воспроизводимость:** 3 раза из 3 (плюс воспроизведение в автотесте `sc002` на `PAN 4000005400005808`, `STAN 573974`).

---

### BR-002: Authorization при отказе `61` (`EXCEEDS_AMOUNT_LIMIT`) увеличивает счётчики `limit_usage` сверх дневного лимита

- **Шаги.**
  1. Поднять стенд `practice-7-bugs` (`docker compose down -v`).
  2. Создать карту `ACTIVE` через `POST http://localhost:8080/api/cards`: `{"bin":"400000","cardholderName":"REPRO TWO","currencyCode":"643","dailyLimit":30000,"monthlyLimit":200000,"initialBalance":100000}` (например, `PAN 4000008243156234`).
  3. Отправить первую покупку `POST /api/transactions` на сумму `20000` (`stan`: `"920011"`, `terminalId`: `"TRM92011"`). Убедиться, что ответ `APPROVED` (`00`).
  4. Отправить вторую покупку `POST /api/transactions` на сумму `15000` (`stan`: `"920012"`, `terminalId`: `"TRM92012"`, суммарно за день `35000 > 30000`).
  5. Проверить ответ Gateway, таблицу `limit_usage` и таблицу `cards`.
- **Ожидалось:** согласно `tz/04-authorization.md` (раздел 2, шаг 4: «Сумма всех одобренных транзакций за сегодня + текущая сумма ≤ dailyLimit»), при отказе `61` (`EXCEEDS_AMOUNT_LIMIT`) счётчики `daily_amount` и `monthly_amount` в `limit_usage` не изменяются и остаются равными `20000.00`.
- **Получено:** Gateway возвращает HTTP `200` с `status="DECLINED"`, `responseCode="61"`, `declineReason="EXCEEDS_AMOUNT_LIMIT"`, баланс остаётся `80000`, но в таблице `limit_usage` значения `daily_amount` и `monthly_amount` увеличиваются с `20000.00` до `35000.00` (превышая `daily_limit = 30000`).
- **Доказательства:**
  - Ответ `POST /api/transactions` (`STAN 920012`, `PAN 4000008243156234`):
    `{"mti":"0100","stan":"920012","rrn":null,"authCode":null,"responseCode":"61","status":"DECLINED","declineReason":"EXCEEDS_AMOUNT_LIMIT","processingTimeMs":10}`
  - Таблица `cards`: `4000008243156234 | available_balance=80000 | daily_limit=30000 | monthly_limit=200000`.
  - Таблица `reservations`: единственная запись на `20000` (`635100000010`, `RESERVED`).
  - Таблица `limit_usage`: `4000008243156234 | 2026-12-17 | 35000.00 | 35000.00` (аналогично для `4000008412476983` / `920022` и `4000001916198997` / `920032`).
- **Severity:** высокая (отклонённые попытки покупок «сжигают» дневной и месячный лимит держателя карты, блокируя последующие легитимные операции даже на небольшие суммы). | **Priority:** высокий (искажает состояние лимитов и ломает базовую финансовую модель контроля расходов).
- **Связи:** требование `tz/04-authorization.md` (раздел 2, шаги 4–5), сценарий `SC-003`.
- **Воспроизводимость:** 3 раза из 3 (плюс воспроизведение в автотесте `sc003` на `PAN 4000006540291407`, `STAN 573976`).

---

### BR-003: Card Management при повторном возврате (`POST /api/cards/{pan}/rollback`) с тем же `rrn` возвращает `200 OK` и зачисляет средства повторно

- **Шаги.**
  1. Поднять стенд `practice-7-bugs` (`docker compose down -v`).
  2. Создать карту `ACTIVE` через `POST http://localhost:8080/api/cards`: `{"bin":"400000","cardholderName":"REPRO THREE","currencyCode":"643","dailyLimit":100000,"monthlyLimit":500000,"initialBalance":100000}` (например, `PAN 4000007459050271`).
  3. Провести покупку `POST /api/transactions` на сумму `30000` (`stan`: `"930001"`), получить `status="APPROVED"` и `rrn` (`"635100000013"`).
  4. Отправить первый `POST http://localhost:8080/api/cards/4000007459050271/rollback` с телом `{"rrn":"635100000013","pan":"4000007459050271","amount":30000}`.
  5. Повторить тот же `POST /api/cards/4000007459050271/rollback` с теми же `rrn`, `pan`, `amount`.
  6. Проверить статус ответа, `availableBalance` карты, таблицы `reservation_rollbacks`, `outbox_event` и `card_notifications`.
- **Ожидалось:** согласно `docs/practice-7/practice-07.md` (сценарий 4: «повтор по тому же `rrn` не возвращает деньги дважды») и контракту `CardController.java` / `GlobalExceptionHandler.java`, повторный rollback по уже отменённому `rrn` отклоняется со статусом `409 Conflict`, баланс остаётся `100000`, в `reservation_rollbacks` остаётся `1` запись.
- **Получено:** второй вызов `POST /api/cards/{pan}/rollback` возвращает HTTP `200 OK`, `availableBalance` увеличивается до `130000` (на `30000` выше исходного баланса), в `reservation_rollbacks` появляются `2` строки с одинаковым `(pan, rrn)`, а в `outbox_event` и `card_notifications` отправляется второе событие `CardServiceRollbackEvent`.
- **Доказательства:**
  - Первый rollback (`PAN 4000007459050271`, `RRN 635100000013`): HTTP `200`, тело: `{"id":"c35ced95-a8e3-48ba-9792-5ab737fac91e","pan":"4000007459050271",...,"availableBalance":100000,...}`.
  - Второй rollback (тот же `RRN 635100000013`): HTTP `200`, тело: `{"id":"c35ced95-a8e3-48ba-9792-5ab737fac91e","pan":"4000007459050271",...,"availableBalance":130000,...}` (аналогично на `4000006204761760` / `635100000014` и `4000008677873742` / `635100000015`).
  - Таблица `reservation_rollbacks`: две записи `4000007459050271 | 635100000013 | 30000`; таблица `flyway_schema_history`: применена миграция `5.9 | drop uk reservation rollbacks`.
  - `outbox_event` и `card_notifications`: два события `CardServiceRollbackEvent` с `{"pan": "4000007459050271", "rrn": "635100000013", "amount": 30000}`.
- **Severity:** критическая (прямая уязвимость / финансовый ущерб: повторный запрос или сетевой ретрай возврата бесконечно «дорисовывает» деньги на баланс карты). | **Priority:** высокий (критический дефект идемпотентности финансовых операций, блокирующий релиз).
- **Связи:** требование идемпотентности возврата (`docs/practice-7/practice-07.md`, `CardController.java` `409 Conflict`), сценарий `SC-004`.
- **Воспроизводимость:** 3 раза из 3 (плюс воспроизведение в автотесте `sc004` на `PAN 4000005948803268`, `RRN 635100000003`).

---

### BR-004: Switch при отказе `61` (`EXCEEDS_AMOUNT_LIMIT`) не публикует транзакцию в RabbitMQ, и запись отсутствует в Transaction Logger

- **Шаги.**
  1. Поднять стенд `practice-7-bugs` (`docker compose down -v`).
  2. Создать карту с `initialBalance=100000`, `dailyLimit=30000`, `monthlyLimit=200000` (`PAN 4000008243156234`).
  3. Провести первую покупку `20000` (`STAN 920011`, `APPROVED`), затем вторую покупку `15000` (`STAN 920012`, ожидается `DECLINED` `61`).
  4. Проверить ответ Gateway, логи контейнера `smp-switch`, `GET /api/transactions/search?pan=4000008243156234` и таблицу `transactions` в PostgreSQL.
- **Ожидалось:** согласно `tz/03-switch.md` (раздел 2, шаг 6: «После получения ответа от Authorization публикуете транзакцию в RabbitMQ» — и `APPROVED`, и `DECLINED` транзакции передаются в `smp.transactions` / `transaction.log`), отказная транзакция `STAN 920012` должна быть опубликована в RabbitMQ и сохранена в Transaction Logger с `status="DECLINED"` и `declineReason="EXCEEDS_AMOUNT_LIMIT"`.
- **Получено:** Gateway вернул `DECLINED` (`61`), в логах `smp-switch` зафиксировано завершение обработки (`TX 920012 | BIN=400000 → ISS001 | Status=DECLINED | 25ms`), но вызов публикации `LoggerClient - Published TX ... to queue` не выполнен; в `GET /api/transactions/search?pan=4000008243156234` возвращается `total: 1` (только первая `APPROVED`-транзакция `920011`), а в таблице `transactions` запись для `STAN 920012` отсутствует.
- **Доказательства:**
  - Логи `smp-switch` (сравнение `APPROVED 920011` и `DECLINED 920012`):
    - `INFO com.processing.service.LoggerClient - Published TX 920011 to queue`
    - `INFO com.processing.service.RouteService - TX 920011 | BIN=400000 → ISS001 | Status=APPROVED | 43ms`
    - `INFO com.processing.service.RouteService - TX 920012 | BIN=400000 → ISS001 | Status=DECLINED | 25ms` (строка `Published TX 920012 to queue` отсутствует; то же для `920022` и `920032`).
  - Ответ `GET http://localhost:8080/api/transactions/search?pan=4000008243156234`: `{"total":1,"transactions":[{"stan":"920011",...,"status":"APPROVED"}]}` (аналогично `total: 1` для `4000008412476983` и `4000001916198997`).
  - Таблица `transactions`: по запросу `WHERE stan LIKE '9%'` найдены все `910001..910003` (`51`), `920011, 920021, 920031` (`00`), `930001..930003` (`00`), но отсутствуют `920012`, `920022`, `920032` (`61`).
- **Severity:** высокая (потеря аудитного следа по отказам превышения лимита: транзакции `61` невидимы в поиске, статистике дашборда и WebSocket-потоке, что затрудняет расследование инцидентов и антифрод-мониторинг). | **Priority:** средний (не искажает баланс, но нарушает полноту логирования и аудит процессинга).
- **Связи:** требование `tz/03-switch.md` (разделы 2–3), сценарий `SC-003` (звено 3).
- **Воспроизводимость:** 3 раза из 3 (плюс воспроизведение в автотесте `sc003` на `PAN 4000006540291407`, `STAN 573976`).
