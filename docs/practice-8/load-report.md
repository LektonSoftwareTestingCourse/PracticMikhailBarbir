# Нагрузочный smoke-отчёт СМП 

---

## 1. Профиль нагрузки и стенд

| Параметр | Значение |
|---|---|
| Дата и время прогона | `2026-12-24 19:14:00Z – 19:20:30Z` (`22:14:00 – 22:20:30 UTC+3`) |
| Ветка | `practice-8` (базовый коммит `a73ae1e` + изменения практики 8) |
| Стенд | Локальный Docker Compose (`docker compose --profile observability up -d`) |
| Генератор | `terminal-simulator` (`POST /api/simulator/terminal/start-continuous` + `POST /api/simulator/terminal/stop`) |
| Сценарий / тип транзакций | `NORMAL` (уникальные `stan`, без дублей) |
| Заданный RPS | `10 TPS` (в 10 раз ниже порога rate limiter Gateway `100 RPS`) |
| Warmup-фаза | `90 с` (`22:14:00 – 22:15:30 UTC+3`, в статистику не входит; разогрев JIT, пулов и кэшей) |
| Измерительная фаза | `300 с` (5 минут, `22:15:30 – 22:20:30 UTC+3`) |
| Объём в измерительной фазе | **`2 996` транзакций** (требование `>= 500` выполнено с ~6-кратным запасом) |

### Подготовка данных и сброс состояния

1. Стенд поднят с профилем наблюдаемости (`docker compose --profile observability up -d`), все 7 сервисов, PostgreSQL, RabbitMQ, Prometheus (`:9090`) и Grafana (`:3001`) в состоянии `UP`.
2. Скриптом [`scripts/load-practice8.ps1`](../../scripts/load-practice8.ps1) создан пул из `50` активных карт (`BIN 400000`, `cardholderName="LOAD TEST"`) через `POST /api/cards` с запасом по балансу и лимитам (`initialBalance = 100 000 000` коп. = 1 000 000 RUB, `dailyLimit = 100 000 000` коп., `monthlyLimit = 500 000 000` коп.), что исключает ложные отказы `51`/`61`.
3. Генерация запущена через `POST /api/simulator/terminal/start-continuous` (`{"tps": 10, "transactionType": "NORMAL"}`) и остановлена через `POST /api/simulator/terminal/stop`.

---

## 2. Метрики и сравнение с порогами

| Метрика | Порог | Факт (измерительная фаза `300 с`) | Источник | Статус |
|---|---|---|---|:---:|
| **Latency p95** | `< 2 с` (`2000 мс`) | **`16.5 мс`** (`p50 = 14.5 мс`, `p99 = 20.7 мс`; max с учётом warmup `53.5 мс`) | Prometheus / Grafana (`Gateway Observability`) | **PASS** |
| **Error rate** | `< 1%` | **`0%`** (`0` HTTP `4xx/5xx/429`, `0` ответов `DECLINED`) | Prometheus / `GET /api/transactions/search?status=DECLINED` | **PASS** |
| **Throughput** | `= заданному RPS` (`10 TPS`, без провала) | **`9.99 TPS`** (`2 996` транзакций за `300 с`) | Prometheus `External TPS` (`application="gateway", uri="UNKNOWN", method="POST"`) | **PASS** |
| **Лаг асинхронного следа** | Записи доезжают в Logger; backlog `Ready` не растёт монотонно | **`Ready = 0`, `Unacked = 0`, `DLQ = 0`**; скорость `Publish = Consumer ack = 20/s` (1:1); все `APPROVED` транзакции в Logger (`0` `DECLINED`) | RabbitMQ Management (`:15672`) + `GET /api/transactions/search` | **PASS** |

---

## 3. Интерпретация результатов и разбор отклонений

### Latency p95 (`16.5 мс` при пороге `< 2000 мс`)
- Порог пройден с более чем 100-кратным запасом. На графике `Latency Percentiles` (`Gateway Observability`) видно, что кратковременный всплеск до ~`53–55 мс` пришёлся именно на первую минуту warmup (`22:14:30`, разогрев JIT и пулов соединений), после чего в измерительной фазе (`22:15:30 – 22:20:30`) задержки стабилизировались в узком коридоре: `p50 = 14.5 мс`, `p95 = 16.5 мс`, `p99 = 20.7 мс`.
- Разбивка `P95 Latency by Service` (`SMP System Overview`) показывает равномерное распределение без узкого места: `authorization` (`2.88 мс`), `switch` (`3.34 мс`), `transaction-logger` (`3.69 мс`), `merchant-acquirer` (`3.74 мс`), `card-management` (`4.07 мс`), `gateway` (`5.38 мс`), `terminal-simulator` (`7.97 мс`).

### Error rate (`0%` при пороге `< 1%`)
- За 5 минут измерительной фазы и по итогам всех прогонов стенда (`11 683` записей в `transaction-logger`) зафиксировано `0` HTTP-ошибок (`4xx/5xx/429`) и `0` бизнес-отказов (`DECLINED`).
- На графиках `Gateway Rejections By Reason` и `Downstream Unavailable By Service` все линии на нуле: запас баланса/лимитов в пуле карт полностью исключил коды `51`/`61`, а нагрузка `10 TPS` не затрагивала rate limiter Gateway (`100 RPS`).

### Throughput (`9.99 TPS` при заданных `10 TPS`)
- Фактический `External TPS` на Gateway (`9.99 req/s`) практически идеально совпадает с заданным профилем `10 TPS` (`2 996` из ожидаемых `3 000` за 300 с).
- В `RPS by Service` каждый внешний запрос транзакции порождает ровно 1 вызов `gateway`/`switch`/`authorization`/`merchant-acquirer` (`10 req/s`) и 2 вызова `card-management` (`20 req/s`: чтение карты `GET` и резервирование `POST /reserve`).
- Ресурсы стенда далеки от насыщения: CPU Gateway — `0.0111%`, JVM Heap — `52.7–80.2 MiB` из `3.81 GiB`.

### Лаг асинхронного следа (`Ready = 0`, `DLQ = 0`, паритет `20/s`)
- В RabbitMQ (скриншот `Overview`) на протяжении всего прогона очереди не копились: `Queued messages` (`Ready`, `Unacked`, `Total`) держатся на `0`, а скорость `Publish` (`20 msg/s`: по 10 событий в `transaction-log` и `card-notifications`) совпадает со скоростью `Consumer ack` (`20 msg/s`) один к одному.
- После остановки генерации очереди `transaction-log`, `transaction-log-dlq`, `card-notifications` и `card-notifications-dlq` пусты (`0` сообщений), а через `GET /api/transactions/search` подтверждена сохранность транзакций (`total = 11 683`, `DECLINED = 0`). Поскольку `Ready = 0` сохранялся весь прогон, консьюмеры `transaction-logger` и `notification-service` справлялись с потоком `10 TPS` без накопления хвоста.

---

## 4. Скриншоты дашбордов

1. **SMP System Overview** (`Total RPS`, `P95 Latency`, `RPS by Service`, `P95 Latency by Service`, `5xx Errors`):

   ![SMP System Overview](img/grafana-system-overview.png)

2. **Gateway Observability** (`Requests By Route`, `Latency Percentiles` p50/p95/p99, `Gateway Rejections By Reason`, `JVM Memory`):

   ![Gateway Observability](img/grafana-gateway-observability.png)

3. **RabbitMQ Management Overview** (`Queued messages: Ready=0 / Unacked=0`, `Message rates: Publish = Consumer ack = 20/s`):

   ![RabbitMQ Queues and Message Rates](img/rabbitmq-queues.png)
