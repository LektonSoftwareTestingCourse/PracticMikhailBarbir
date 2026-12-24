<#
.SYNOPSIS
    Нагрузочный smoke-прогон для Практики 8 (Часть Б).
.DESCRIPTION
    1. Проверяет доступность Gateway, Terminal Simulator, Prometheus, Grafana и RabbitMQ.
    2. Создаёт пул из 50 карт с запасом по балансу и лимитам (1 000 000 RUB).
    3. Запускает непрерывную генерацию (start-continuous):
       - Warmup: 90 секунд (вне статистики)
       - Измерительная фаза: 300 секунд (5 минут, >= 500 транзакций при TPS >= 2)
    4. Останавливает генератор (POST /api/simulator/terminal/stop).
    5. Снимает итоговые метрики из Prometheus, RabbitMQ Management API и Transaction Logger.
#>
param(
    [int]$Tps = 10,
    [int]$WarmupSeconds = 90,
    [int]$MeasureSeconds = 300,
    [int]$CardPoolSize = 50,
    [string]$GatewayUrl = "http://localhost:8080",
    [string]$PrometheusUrl = "http://localhost:9090",
    [string]$RabbitMgmtUrl = "http://localhost:15672"
)

$ErrorActionPreference = "Stop"

$rabbitAuth = [Convert]::ToBase64String([System.Text.Encoding]::ASCII.GetBytes("smp:smp"))
$rabbitHeaders = @{ Authorization = "Basic $rabbitAuth" }

function Wait-Endpoint([string]$Url, [string]$Name, [int]$MaxAttempts = 30, [hashtable]$Headers = @{}) {
    for ($i = 1; $i -le $MaxAttempts; $i++) {
        try {
            $resp = Invoke-WebRequest -Uri $Url -Headers $Headers -UseBasicParsing -TimeoutSec 3
            if ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 300) {
                Write-Host "[OK] $Name доступен ($Url)"
                return
            }
        } catch {
            Start-Sleep -Seconds 2
        }
    }
    throw "Сервис $Name не ответил по адресу $Url за $MaxAttempts попыток."
}

function Query-Prometheus([string]$PromQl) {
    $encoded = [System.Uri]::EscapeDataString($PromQl)
    $resp = Invoke-RestMethod -Uri "$PrometheusUrl/api/v1/query?query=$encoded" -Method Get -TimeoutSec 10
    if ($resp.status -ne "success" -or -not $resp.data.result -or $resp.data.result.Count -eq 0) {
        return $null
    }
    return [double]$resp.data.result[0].value[1]
}

function Get-RabbitStats {
    $raw = Invoke-RestMethod -Uri "$RabbitMgmtUrl/api/queues" -Headers $rabbitHeaders -TimeoutSec 5
    $queues = @($raw)
    $txLog = $queues | Where-Object { $_.name -eq "transaction-log" } | Select-Object -First 1
    $txDlq = $queues | Where-Object { $_.name -eq "transaction-log-dlq" } | Select-Object -First 1
    return [PSCustomObject]@{
        Ready   = if ($txLog) { [int]$txLog.messages_ready } else { 0 }
        Unacked = if ($txLog) { [int]$txLog.messages_unacknowledged } else { 0 }
        Dlq     = if ($txDlq) { [int]$txDlq.messages } else { 0 }
    }
}

Write-Host "=== 1. Проверка стека наблюдаемости ==="
Wait-Endpoint "$GatewayUrl/health" "Gateway"
Wait-Endpoint "http://localhost:8085/health" "Terminal Simulator"
Wait-Endpoint "$PrometheusUrl/-/ready" "Prometheus"
Wait-Endpoint "http://localhost:3001/api/health" "Grafana"
Wait-Endpoint "$RabbitMgmtUrl/api/aliveness-test/%2F" "RabbitMQ Management" -Headers $rabbitHeaders

Write-Host "`n=== 2. Создание пула из $CardPoolSize карт ==="
for ($i = 1; $i -le $CardPoolSize; $i++) {
    $body = @{
        bin = "400000"
        cardholderName = "LOAD TEST"
        currencyCode = "643"
        dailyLimit = 100000000
        monthlyLimit = 500000000
        initialBalance = 100000000
    } | ConvertTo-Json
    Invoke-RestMethod -Uri "$GatewayUrl/api/cards" -Method Post -ContentType "application/json" -Body $body | Out-Null
}
Write-Host "[OK] Создано карт: $CardPoolSize"

$beforeAll = (Invoke-RestMethod -Uri "$GatewayUrl/api/transactions/search?limit=1").total
$beforeDeclined = (Invoke-RestMethod -Uri "$GatewayUrl/api/transactions/search?status=DECLINED&limit=1").total

Write-Host "`n=== 3. Запуск нагрузки (TPS=$Tps, Warmup=${WarmupSeconds}s, Измерение=${MeasureSeconds}s) ==="
$startBody = @{ tps = $Tps; transactionType = "NORMAL" } | ConvertTo-Json
Invoke-RestMethod -Uri "$GatewayUrl/api/simulator/terminal/start-continuous" -Method Post -ContentType "application/json" -Body $startBody | Out-Null

Write-Host "[WARMUP] Разогрев ${WarmupSeconds}s (в статистику не входит)..."
Start-Sleep -Seconds $WarmupSeconds

$measureStart = (Get-Date).ToUniversalTime()
$measureStartIso = $measureStart.ToString("yyyy-MM-ddTHH:mm:ssZ")
Write-Host "[MEASURE] Старт измерительной фазы: $measureStartIso"

$elapsed = 0
$step = 30
while ($elapsed -lt $MeasureSeconds) {
    $sleepFor = [Math]::Min($step, $MeasureSeconds - $elapsed)
    Start-Sleep -Seconds $sleepFor
    $elapsed += $sleepFor

    $tpsVal = Query-Prometheus 'sum(rate(http_server_requests_seconds_count{application="gateway",uri="UNKNOWN",method="POST"}[1m]))'
    $rmq = Get-RabbitStats
    $tpsStr = if ($null -ne $tpsVal) { [math]::Round($tpsVal, 2) } else { "n/a" }
    Write-Host ("  +{0}s / {1}s | External TPS(1m)={2} | RabbitMQ Ready={3} Unacked={4} DLQ={5}" -f $elapsed, $MeasureSeconds, $tpsStr, $rmq.Ready, $rmq.Unacked, $rmq.Dlq)
}

Invoke-RestMethod -Uri "$GatewayUrl/api/simulator/terminal/stop" -Method Post | Out-Null
$measureEnd = (Get-Date).ToUniversalTime()
$measureEndIso = $measureEnd.ToString("yyyy-MM-ddTHH:mm:ssZ")
Write-Host "[MEASURE] Остановка генерации: $measureEndIso"

Write-Host "`nОжидание 10s для доезда асинхронного следа..."
Start-Sleep -Seconds 10

Write-Host "`n=== 4. Итоговые метрики измерительной фазы (${MeasureSeconds}s) ==="
$window = "${MeasureSeconds}s"
$totalReq = Query-Prometheus "sum(increase(http_server_requests_seconds_count{application=`"gateway`",uri=`"UNKNOWN`",method=`"POST`"}[$window]))"
$errHttp = Query-Prometheus "sum(increase(http_server_requests_seconds_count{application=`"gateway`",uri=`"UNKNOWN`",method=`"POST`",status=~`"5..|429|4..`"}[$window]))"
$p95Sec = Query-Prometheus "histogram_quantile(0.95, sum(rate(http_server_requests_seconds_bucket{application=`"gateway`",uri=`"UNKNOWN`",method=`"POST`"}[$window])) by (le))"
$avgTps = Query-Prometheus "sum(rate(http_server_requests_seconds_count{application=`"gateway`",uri=`"UNKNOWN`",method=`"POST`"}[$window]))"

$rmqEnd = Get-RabbitStats
$afterAll = (Invoke-RestMethod -Uri "$GatewayUrl/api/transactions/search?limit=1").total
$afterDeclined = (Invoke-RestMethod -Uri "$GatewayUrl/api/transactions/search?status=DECLINED&limit=1").total
$loggedDelta = $afterAll - $beforeAll
$declinedDelta = $afterDeclined - $beforeDeclined

$totalVal = if ($null -ne $totalReq) { [math]::Round($totalReq, 0) } else { 0 }
$errHttpVal = if ($null -ne $errHttp) { [math]::Round($errHttp, 0) } else { 0 }
$p95Ms = if ($null -ne $p95Sec) { [math]::Round($p95Sec * 1000, 1) } else { "n/a" }
$avgTpsVal = if ($null -ne $avgTps) { [math]::Round($avgTps, 2) } else { "n/a" }
$totalErrors = $errHttpVal + $declinedDelta
$errPct = if ($totalVal -gt 0) { [math]::Round(($totalErrors / $totalVal) * 100, 3) } else { 0 }

Write-Host "Период измерения        : $measureStartIso .. $measureEndIso"
Write-Host "Транзакций (измер. фаза): $totalVal (порог >= 500)"
Write-Host "Фактический External TPS: $avgTpsVal (задано: $Tps)"
Write-Host "Latency p95             : $p95Ms ms (порог < 2000 ms)"
Write-Host "Ошибки HTTP (4xx/5xx)   : $errHttpVal | Отказы DECLINED (всего за прогон): $declinedDelta | Error rate: $errPct% (порог < 1%)"
Write-Host "RabbitMQ transaction-log: Ready=$($rmqEnd.Ready), Unacked=$($rmqEnd.Unacked), DLQ=$($rmqEnd.Dlq)"
Write-Host "В Logger (warmup+измер.): $loggedDelta новых записей"
