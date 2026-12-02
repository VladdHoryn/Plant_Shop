# ЛР-10: шпаргалка до захисту (CloudWatch у LocalStack: метрики, alarm-и, графіки)

Репозиторій: `https://github.com/VladdHoryn/Plant_Shop.git`, гілка `lab/DevOps_lab_10`.
Повний звіт і теорія: `docs/DevOps_lab_10.md`. Усі команди — у **Git Bash з кореня репозиторію**.
Kubernetes/minikube не потрібні. На Windows використовувати **`127.0.0.1`, а не `localhost`**.

| Що | Значення |
|---|---|
| Застосунок | `plantshop/plant-api:1.2.0`: `plant-api-1..3` за nginx `127.0.0.1:8100`, напряму `127.0.0.1:8101..8103` |
| Метрики | namespace `PlantShop/PlantApi`: `Requests`, `Errors` (5xx), `ClientErrors` (4xx), `Latency` (мс), `ErrorRate` (%); виміри `Service=plant-api` і `Instance=plant-api-N`; `PutMetricData` раз на 10 с з кожного екземпляра |
| Alarm-и | `plant-api-high-error-rate` (`ErrorRate` Average > 5 %), `plant-api-high-latency` (`Latency` Average > 200 мс); період 30 с, 2 з 2; дії → SNS `plantshop-alerts` → SQS `plantshop-alerts-inbox` |
| Графіки | Grafana `http://127.0.0.1:3001` (CloudWatch data source → LocalStack), дашборд «Plant API: CloudWatch metrics (LocalStack)» |
| Збій на вимогу | `POST /chaos?failRate=..&delayMs=..` на 8101..8103 (`scripts/lab10-chaos.sh`) |
| Сценарії | `scripts/lab10-up.sh`, `lab10-down.sh`, `lab10-load.sh`, `lab10-stats.sh`, `lab10-alarms.sh`, `lab10-chaos.sh` |

План показу: **стек і метрики в CloudWatch** → **`PutMetricData` у коді** → **читання і розрахунок
(`lab10-stats.sh`)** → **alarm-и** → **навантаження** → **помилки → ALARM → OK** → **затримка → ALARM → OK**
→ **графіки в Grafana** → висновки.

Змінні для `aws` у цьому терміналі (як у ЛР-8):

```bash
export AWS_ENDPOINT_URL=http://127.0.0.1:4566 AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test \
       AWS_DEFAULT_REGION=us-east-1 AWS_PAGER="" MSYS_NO_PATHCONV=1
```

---

## 1. Підготовка (за 10 хв до захисту)

1. Запустити **Docker Desktop**. `minikube stop`, якщо працює.
2. Перевірити токен LocalStack (значення не друкувати): `grep -c '^LOCALSTACK_AUTH_TOKEN=.\+' localstack/.env` → `1`.
3. Підняти все (≈1 хв; `SKIP_BUILD=1` — без збірки jar):
   ```bash
   scripts/lab10-up.sh
   ```
   В кінці — 4 контейнери `healthy`, таблиця alarm-ів у стані `OK`, Grafana на `:3001`.
4. `docker pull williamyeh/hey` (генератор навантаження) — заздалегідь.
5. Відкрити Grafana `http://127.0.0.1:3001` (останні 15 хв, оновлення 10 с), період 30 с.
6. Запустити фонове рівне навантаження на весь захист (≈100 req/s), щоб графіки не були порожні:
   ```bash
   DURATION=30m scripts/lab10-load.sh baseline &
   ```

---

## 2. Демонстрація

### 2.1 Доступ до CloudWatch API у LocalStack (п. 1)

```bash
grep SERVICES localstack/docker-compose.yml                  # ...,cloudwatch,sns,sqs
curl -s 127.0.0.1:4566/_localstack/health | tr ',' '\n' | grep -E 'cloudwatch|sns|sqs'
aws cloudwatch list-metrics --namespace PlantShop/PlantApi \
  --query 'Metrics[].[MetricName,Dimensions[0].Name,Dimensions[0].Value]' --output table
```

### 2.2 Збір і публікація метрик (п. 2, 3)

Показати код: `plant-lambda/src/main/java/com/plantshop/lambda/metrics/CloudWatchRequestMetrics.java`
(агрегація в пам'яті, один `PutMetricData` раз на 10 с, `StatisticValues` для `Latency` і `ErrorRate`)
і виклик `metrics.record(...)` у `PlantHttpServer.handle`. Пояснити:
- `/health` не рахується (healthcheck Docker кожні 5 с спотворив би числа);
- `ErrorRate`: кожен запит — зразок 100 (5xx) або 0, тож `Average` = точна частка помилок, зважена за
  кількістю запитів (metric math LocalStack не підтримує);
- виміри: `Service` — агрегат, `Instance` — розбивка (CloudWatch сам між вимірами не агрегує).

```bash
docker logs plantshop-lb-plant-api-1-1 2>&1 | grep started     # "metrics":"PlantShop/PlantApi every 10s"
```

Опублікувати точку вручну (для наочності API):

```bash
aws cloudwatch put-metric-data --namespace Demo/Manual --metric-name Hello --value 42 --unit Count
aws cloudwatch get-metric-statistics --namespace Demo/Manual --metric-name Hello \
  --start-time $(date -u -d '-5 min' +%FT%TZ) --end-time $(date -u -d '+1 min' +%FT%TZ) --period 60 --statistics Sum
```

### 2.3 Читання метрик і розрахунок показників (п. 4, 5)

```bash
scripts/lab10-stats.sh 5 30          # GetMetricData: запити, req/s, 5xx, 4xx, err%, avg/max мс, по екземплярах
STATISTICS=1 scripts/lab10-stats.sh 5 60   # + те саме через GetMetricStatistics
aws cloudwatch get-metric-statistics --namespace PlantShop/PlantApi --metric-name Requests \
  --dimensions Name=Service,Value=plant-api --start-time $(date -u -d '-10 min' +%FT%TZ) \
  --end-time $(date -u +%FT%TZ) --period 60 --statistics Sum --output table
```

Формули: req/s = `Requests.Sum / period`; частка помилок = `Errors.Sum / Requests.Sum`;
середній час = `Latency.Sum / Latency.SampleCount` (= `Latency.Average`).

### 2.4 Alarm-и (п. 6)

```bash
sed -n '/put-metric-alarm --alarm-name plant-api-high-error-rate/,/LATENCY_THRESHOLD_MS" "\${common\[@\]}"/p' scripts/lab10-alarms.sh
aws cloudwatch describe-alarms --alarm-name-prefix plant-api \
  --query 'MetricAlarms[].[AlarmName,MetricName,Statistic,Threshold,Period,EvaluationPeriods,StateValue]' --output table
```

### 2.5 Помилки → ALARM → OK (п. 7, 8)

Термінал 2 — стани alarm-ів кожні 5 с:

```bash
while true; do echo "$(date +%T) $(aws cloudwatch describe-alarms --alarm-name-prefix plant-api --query 'MetricAlarms[].[AlarmName,StateValue]' --output text | tr '\t\n' '= ')"; sleep 5; done
```

Термінал 1:

```bash
scripts/lab10-chaos.sh 0.2           # 20 % відповідей 500 на всіх трьох екземплярах
```

Очікування (з репетиції, розділ 5 звіту): за 65–78 с (перевірка LocalStack раз на хвилину) `plant-api-high-error-rate` → `ALARM`;
у Grafana «Error rate» ≈20 %, «Errors per period» росте. Потім:

```bash
scripts/lab10-chaos.sh reset
```

і за 1,5–2,5 хв → `OK` (у репетиції 93–137 с). Повідомлення SNS:

```bash
Q=$(aws sqs get-queue-url --queue-name plantshop-alerts-inbox --query QueueUrl --output text)
aws sqs receive-message --queue-url $Q --max-number-of-messages 10 \
  --query 'Messages[].Body' --output text | grep -o '"AlarmName": "[^"]*"\|"NewStateValue": "[^"]*"\|"NewStateReason": "[^"]*"'
aws cloudwatch describe-alarm-history --alarm-name plant-api-high-error-rate --history-item-type StateUpdate \
  --query 'AlarmHistoryItems[].[Timestamp,HistorySummary]' --output text
```

### 2.6 Затримка → ALARM → OK (п. 8)

```bash
scripts/lab10-chaos.sh 0 300         # +300 мс до кожного запиту
# ... ≈76 с: plant-api-high-latency -> ALARM, після reset ≈75 с -> OK; у Grafana середній час ≈300 мс
scripts/lab10-chaos.sh reset
```

Пояснити падіння пропускної здатності при фіксованій кількості клієнтів (закон Літтла:
10 воркерів / 0,3 с ≈ 33 req/s замість 100).

Тільки один екземпляр (видно на панелях «per instance»):

```bash
scripts/lab10-chaos.sh 0.5 0 2       # лише plant-api-2: 50 % помилок -> загальна частка ≈ 17 %
scripts/lab10-chaos.sh reset
```

### 2.7 Графіки (п. 9)

Grafana `http://127.0.0.1:3001`: RPS загалом і по екземплярах, частка помилок з лінією порогу 5 %,
час відповіді з лінією 200 мс, 5xx/4xx за період, розбивка по екземплярах. Дашборд і data source —
з файлів (`cloudwatch/grafana/`), не накликані вручну. Перемикач «Period, s» (10/30/60) змінює період
агрегації в запитах `GetMetricData`. Знімки з репетиції — `docs/lab10/*.jpg`.

### 2.8 (За бажанням) Пік і відмова екземпляра

```bash
DURATION=1m scripts/lab10-load.sh peak          # без обмеження швидкості, 50 клієнтів
DURATION=3m scripts/lab10-load.sh instance-down # plant-api-2 зупинено на середню хвилину
```

---

## 3. Після захисту

```bash
kill %1 2>/dev/null; scripts/lab10-chaos.sh reset
scripts/lab10-down.sh          # Grafana, nginx, екземпляри
scripts/lab10-down.sh --all    # і LocalStack (метрики, alarm-и, таблиця втрачаються)
```

---

## 4. Команди, які можуть попросити

| Питання | Команда |
|---|---|
| Які метрики є | `aws cloudwatch list-metrics --namespace PlantShop/PlantApi --output table` |
| Запитів за останні 5 хв | `aws cloudwatch get-metric-statistics --namespace PlantShop/PlantApi --metric-name Requests --dimensions Name=Service,Value=plant-api --start-time $(date -u -d '-5 min' +%FT%TZ) --end-time $(date -u +%FT%TZ) --period 300 --statistics Sum` |
| Середній/максимальний час одного екземпляра | те саме з `--metric-name Latency --dimensions Name=Instance,Value=plant-api-1 --statistics Average Maximum` |
| Частка помилок | `--metric-name ErrorRate --statistics Average` (у %), або `Errors.Sum / Requests.Sum` |
| Змінити поріг | `ERROR_RATE_THRESHOLD=10 scripts/lab10-alarms.sh` (put-metric-alarm замінює alarm) |
| Примусово змінити стан | `aws cloudwatch set-alarm-state --alarm-name plant-api-high-latency --state-value ALARM --state-reason test` |
| Вимкнути дії | `aws cloudwatch disable-alarm-actions --alarm-names plant-api-high-error-rate` |
| Поточні збої | `scripts/lab10-chaos.sh show` |
| Тести | `./mvnw -f plant-lambda/pom.xml test` (53 тести) |

---

## 5. Типові проблеми

| Симптом | Причина / що робити |
|---|---|
| `list-metrics` порожньо | LocalStack без `cloudwatch` у `SERVICES` або перезапускався (стан у пам'яті): `scripts/lab10-up.sh` |
| У Grafana «No data» | немає трафіку (лічильники 0, `Latency`/`ErrorRate` не публікуються без запитів) або діапазон часу |
| Alarm довго не повертається в `OK` | особливість оцінювання LocalStack (розділ 6 звіту): чекати 2–4 хв або `set-alarm-state ... OK` |
| Числа по `Service` подвоєні | у LocalStack лишилися старі ряди з вимірами `Service+Instance` (версія до виправлення): `scripts/lab10-down.sh --all` і `scripts/lab10-up.sh` |
| `metrics-publish-failed` у логах екземпляра | LocalStack недоступний; запити обслуговуються, вікно метрик втрачається |
| Кожен запит ≈200 мс | `localhost` замість `127.0.0.1` |
