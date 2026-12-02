# Лабораторна робота №10. Моніторинг та аналіз метрик хмарного застосунку за допомогою Amazon CloudWatch у LocalStack

**Дисципліна:** Технології DevOps
**Проєкт:** Plant Shop — інтернет-магазин рослин (Java 21); у цій роботі — Plant API з ЛР-8/9 (три екземпляри за nginx), що публікує власні метрики в CloudWatch
**Студент:** Горин Владислав (GitHub `VladdHoryn`)
**Репозиторій:** https://github.com/VladdHoryn/Plant_Shop, гілка `lab/DevOps_lab_10`

---

## 1. Мета роботи

Реалізувати збір метрик застосунку з використанням Amazon CloudWatch, налаштувати правила контролю
показників та дослідити зміну метрик під час різних сценаріїв навантаження.

Завдання:

1. Налаштувати доступ до CloudWatch API у LocalStack.
2. Реалізувати збір кількості оброблених запитів, помилок і тривалості обробки запитів.
3. Організувати публікацію власних метрик через `PutMetricData`.
4. Отримати збережені метрики через `GetMetricStatistics` або `GetMetricData`.
5. Обчислити кількість запитів за часовий інтервал, частку помилок та середній час відповіді.
6. Створити CloudWatch Alarm для контролю перевищення заданого порогу.
7. Згенерувати контрольоване навантаження та дослідити зміну метрик.
8. Штучно створити ситуацію з підвищеною кількістю помилок або затримок і перевірити перехід Alarm
   у відповідний стан.
9. Побудувати графіки отриманих показників.
10. Підготувати висновки щодо продуктивності та стабільності застосунку.

Результат: налаштована система збору метрик CloudWatch із пороговими сповіщеннями та графіками, які
відображають поведінку застосунку за різних умов.

---

## 2. Теорія

### 2.1 Модель даних CloudWatch

CloudWatch Metrics — сховище часових рядів, у яке сервіси AWS і застосунки **надсилають** (push) точки.

| Поняття | Що це | У цій роботі |
|---|---|---|
| **Namespace** | контейнер метрик, ізолює їх одна від одної; сервіси AWS мають `AWS/<Service>`, власні — довільні | `PlantShop/PlantApi` |
| **Metric** | ім'я часового ряду в межах namespace | `Requests`, `Errors`, `ClientErrors`, `Latency`, `ErrorRate` |
| **Dimension** | пара ім'я=значення, частина ідентичності метрики (до 30 на метрику); *кожна унікальна комбінація — окрема метрика* | `Service=plant-api` (агрегат), `Instance=plant-api-N` |
| **Datapoint** | значення (або набір статистик) з міткою часу і одиницею (`Count`, `Milliseconds`, `Percent`, …) | одна точка на метрику за інтервал публікації (10 с) |
| **Period** | довжина інтервалу, за який CloudWatch агрегує точки при читанні | 10, 30, 60 с |
| **Statistic** | агрегат за період: `SampleCount`, `Sum`, `Average`, `Minimum`, `Maximum`; розширені — перцентилі `pNN`, `TM`, `WM` тощо | `Sum` для лічильників, `Average`/`Maximum` для часу |
| **Resolution** | стандартна (1 хв) або висока (`StorageResolution=1`, до 1 с) | висока: дозволяє періоди 10/30 с |

Важливі властивості:

- **CloudWatch не агрегує між вимірами.** Метрика `Requests{Service=plant-api,Instance=plant-api-1}` і
  `Requests{Service=plant-api}` — два незалежні ряди. Якщо потрібна і сума по сервісу, і розбивка по
  екземплярах, застосунок має надсилати обидва ряди (так і зроблено).
- **Зберігання (retention)** залежить від роздільності: точки з періодом < 60 с — 3 год, 1 хв — 15 днів,
  5 хв — 63 дні, 1 год — 15 місяців (старі точки агрегуються в грубіші).
- Метрики не видаляються явно: ряд «зникає», коли в нього 15 місяців не пишуть.
- Ціна в AWS — за кожну унікальну метрику (комбінацію вимірів) і за API-виклики, тому вимірами
  мають бути речі з малою кардинальністю (сервіс, екземпляр, маршрут), а не `requestId` чи `userId` —
  та сама вимога низької кардинальності, що й для міток Prometheus у ЛР-7.

### 2.2 Публікація: `PutMetricData`

Один виклик приймає до 1000 метрик (до 1 MB). Значення можна передати трьома способами:

1. `Value` — одне спостереження (лічильник за інтервал, разове вимірювання).
2. `StatisticValues` (`SampleCount`, `Sum`, `Minimum`, `Maximum`) — **вже агреговані на клієнті**
   статистики; CloudWatch потім правильно рахує `Average = ΣSum / ΣSampleCount` за будь-який період.
3. `Values` + `Counts` — до 150 різних значень із кратностями (гістограма), що дає змогу рахувати
   перцентилі.

Клієнтська агрегація — стандартна практика: замість виклику API на кожен HTTP-запит застосунок
накопичує лічильники в пам'яті і раз на N секунд надсилає один `PutMetricData`. Це зменшує кількість
викликів (у AWS — гроші і throttling) і не додає мережевої затримки до запитів користувачів.

Альтернативи: **Embedded Metric Format** (EMF) — JSON-рядок у логах, з якого CloudWatch Logs сам
видобуває метрики (зручно для Lambda, бо не потрібен синхронний виклик); **CloudWatch Agent**
(збирає метрики ОС і StatsD/collectd); **AWS Distro for OpenTelemetry**.

### 2.3 Читання: `GetMetricStatistics` і `GetMetricData`

| | `GetMetricStatistics` | `GetMetricData` |
|---|---|---|
| Метрик за виклик | одна | до 500 запитів (`MetricDataQueries`) |
| Статистики | кілька стандартних (`--statistics`) або розширені (`--extended-statistics`) | одна на запит (`Stat`) |
| Метрична математика | ні | так: `Expression` (`100*e/r`, `RATE()`, `SEARCH()`, `FILL()` …) |
| Пагінація, порядок | ні | `NextToken`, `ScanBy` |
| Призначення | прості запити, скрипти | дашборди, звіти, Grafana |

Запит має збігатися з метрикою **точно за всіма вимірами**; період — кратний 60 с для стандартної
роздільності (або 1/5/10/30 с для високої).

### 2.4 Alarm: стани і оцінювання

Metric alarm стежить за однією метрикою (або виразом метричної математики) і має три стани:
`OK`, `ALARM`, `INSUFFICIENT_DATA`. Параметри оцінювання:

- `Period` і `Statistic` — як агрегувати точки (наприклад, `Average` за 30 с);
- `Threshold` і `ComparisonOperator` (`GreaterThanThreshold` тощо);
- `EvaluationPeriods` (N) і `DatapointsToAlarm` (M) — «M з N»: alarm спрацьовує, коли M з останніх N
  періодів порушують поріг. M=N=1 — найшвидша, але найбільш «нервова» реакція; 2 з 2 відсіює
  поодинокі сплески; 3 з 5 — компроміс для шумних метрик;
- `TreatMissingData` — що робити з періодами без даних: `missing` (за замовчуванням, стан не
  змінюється / `INSUFFICIENT_DATA`), `notBreaching` (вважати нормою), `breaching` (вважати порушенням,
  корисно для «heartbeat»-метрик), `ignore`.

Час реакції ≈ `M × Period` + затримка надходження даних + інтервал оцінювання. Дії (`AlarmActions`,
`OKActions`, `InsufficientDataActions`) виконуються **на переході** між станами: SNS-повідомлення,
Auto Scaling policy, EC2 action, Systems Manager. Composite alarm поєднує кілька alarm-ів булевим
виразом (`ALARM(a) AND ALARM(b)`), щоб зменшити шум сповіщень.

### 2.5 Push (CloudWatch) проти pull (Prometheus, ЛР-7)

| | CloudWatch (ця робота) | Prometheus (ЛР-7) |
|---|---|---|
| Модель | застосунок **надсилає** (`PutMetricData`) | сервер **забирає** (`/actuator/prometheus`, ServiceMonitor) |
| Ідентичність ряду | namespace + ім'я + dimensions | ім'я + labels |
| Агрегація між рядами | немає (тільки те, що надіслано, або metric math) | будь-яка в запиті (`sum by (...)`) |
| Клієнтська частина | агрегат за інтервал (`StatisticValues`) | монотонні лічильники + гістограма, `rate()` на сервері |
| Перцентилі | `Values/Counts` або розширені статистики | `histogram_quantile` з бакетів |
| Мова запитів | статистики + metric math | PromQL |
| Правила | CloudWatch Alarm → SNS | PrometheusRule → Alertmanager |
| Якщо застосунок «упав» | точки просто перестають надходити → `TreatMissingData` | ціль `up == 0`, видно одразу |
| Хто керує | AWS (керований сервіс, оплата за метрики/виклики) | ви (свій кластер, сховище) |

### 2.6 Що з цього емулює LocalStack

LocalStack 2026.11 (план Hobby) реалізує 20 з 55 операцій CloudWatch: `PutMetricData`,
`GetMetricStatistics`, `GetMetricData`, `ListMetrics`, `PutMetricAlarm`, `DescribeAlarms`,
`DescribeAlarmHistory`, `SetAlarmState`, дашборди, теги. Alarm-и **дійсно оцінюються** і змінюють стан,
дії — лише SNS. Не реалізовано: `GetMetricWidgetImage` (рендер графіків), anomaly detection, metric
streams, Metrics Insights. Відмінності, виміряні в цій роботі, — у розділі 6.

---

## 3. Середовище

| Компонент | Версія / значення |
|---|---|
| ОС | Windows 11 Pro, Git Bash |
| Docker | Docker Desktop, Engine 29.8.0; VM: 8 CPU, 11.7 GiB |
| JDK / Maven | Corretto 21.0.12, Maven Wrapper; AWS SDK for Java 2.59.14 (`cloudwatch`, `dynamodb`) |
| AWS-емулятор | LocalStack 2026.11.1 (`plantshop-localstack`), `SERVICES=lambda,apigateway,dynamodb,iam,sts,logs,cloudwatch,sns,sqs` |
| AWS CLI | 2.43.1 |
| Застосунок | `plantshop/plant-api:1.2.0` × 3 (`cpus: 0.5`, `mem_limit: 256m`, ≈75 MiB), за nginx 1.30.8 (з ЛР-9) |
| Графіки | Grafana 13.3.2 (`grafana/grafana:13.3.2`), вбудований CloudWatch data source → LocalStack |
| Навантаження | `williamyeh/hey` у контейнері в мережі стеку |

Kubernetes/minikube у цій роботі не використовується.

---

## 4. Архітектура рішення

```
     hey (контейнер)  /  curl, AWS CLI (Windows host)
           |  HTTP                                    POST /chaos (8101..8103): штучні помилки/затримки
           v
   +----------------+  round-robin
   |  lb (nginx)    |------------+------------+
   +----------------+            |            |
           v                     v            v
   +--------------+     +--------------+  +--------------+
   | plant-api-1  |     | plant-api-2  |  | plant-api-3  |   Java 21, JDK HttpServer, PlantHandler (ЛР-8)
   | RequestMetrics|    | ...          |  | ...          |   на кожен запит: record(status, тривалість)
   +------+-------+     +------+-------+  +------+-------+   раз на 10 с: ОДИН PutMetricData
          |  PutMetricData      |                 |
          +---------------------+-----------------+
                                v
   +--------------------------------------------------------------+
   | LocalStack :4566                                             |
   |  CloudWatch: namespace PlantShop/PlantApi                    |
   |    alarms plant-api-high-error-rate / -high-latency          |
   |        | AlarmActions + OKActions                            |
   |        v                                                     |
   |  SNS plantshop-alerts --(raw)--> SQS plantshop-alerts-inbox  |
   |  DynamoDB plantshop-plants (дані застосунку, з ЛР-8/9)        |
   +--------------------------------------------------------------+
          ^  GetMetricData                    ^  GetMetricData / GetMetricStatistics
          |                                   |
   +--------------+                  scripts/lab10-stats.sh (AWS CLI + awk)
   | Grafana :3001|  CloudWatch data source, endpoint = LocalStack
   +--------------+
```

### 4.1 Дизайн метрик

Namespace `PlantShop/PlantApi`, кожен екземпляр надсилає раз на `METRICS_FLUSH_SECONDS` (10 с):

| Метрика | Одиниця | Як надсилається | Що означає |
|---|---|---|---|
| `Requests` | Count | `Value` = кількість запитів за вікно (0, якщо їх не було) | оброблені запити |
| `Errors` | Count | `Value` | відповіді 5xx |
| `ClientErrors` | Count | `Value` | відповіді 4xx (помилки клієнта, не впливають на alarm) |
| `Latency` | Milliseconds | `StatisticValues` {SampleCount = запити, Sum, Min, Max тривалостей} | час обробки в застосунку |
| `ErrorRate` | Percent | `StatisticValues` {SampleCount = запити, Sum = 100 × помилки, Min, Max} | частка 5xx: `Average` = точний відсоток |

- **Виміри.** Кожна метрика надсилається двічі: з `Service=plant-api` (агрегат усіх екземплярів, на
  нього дивляться alarm-и і головні графіки) і з `Instance=plant-api-N` (розбивка). Не
  `Service+Instance` — див. розділ 6, проблема 3.
- **`ErrorRate` замість метричної математики.** Кожен запит розглядається як зразок зі значенням 100
  (5xx) або 0. Тоді за будь-який період і для будь-якої кількості екземплярів
  `Average = ΣSum / ΣSampleCount = 100 × помилки / запити` — точна, зважена за запитами частка помилок.
  Звичайний спосіб (`100*Errors/Requests` у `GetMetricData`/alarm) LocalStack не підтримує.
- **Що вимірюється.** Усі запити, крім `/health` (healthcheck Docker кожні 5 с спотворив би числа) і
  `/chaos`. Тривалість — від прийому запиту до готової відповіді в застосунку, включно зі штучною
  затримкою; мережа і nginx сюди не входять (їх видно на клієнті, `hey`).
- **Надійність.** Агрегація в пам'яті (`synchronized`, ≈мікросекунди), окремий daemon-потік для
  відправки; помилка `PutMetricData` логується (`metrics-publish-failed`) і вікно відкидається —
  метрики ніколи не ламають і не сповільнюють запит. На SIGTERM останнє вікно відправляється після
  завершення запитів.

### 4.2 Нові та змінені файли

| Файл | Що |
|---|---|
| `plant-lambda/src/main/java/com/plantshop/lambda/metrics/RequestMetrics.java` | інтерфейс `record(status, nanos)`, no-op реалізація |
| `.../metrics/MetricsWindow.java` | агрегація між відправками (лічильники, сума/мін/макс тривалості) |
| `.../metrics/CloudWatchRequestMetrics.java` | `PutMetricData` раз на N с, дизайн з 4.1 |
| `.../metrics/MetricsConfig.java` | `METRICS_ENABLED`, `METRICS_NAMESPACE`, `METRICS_FLUSH_SECONDS`, `SERVICE_NAME`, `METRICS_STORAGE_RESOLUTION` |
| `.../server/FaultInjector.java` | `FAIL_RATE`, `DELAY_MS` при старті, зміна через `/chaos` під час роботи |
| `.../server/PlantHttpServer.java` | виклик `metrics.record` і `FaultInjector` на кожен запит, endpoint `/chaos` |
| `.../server/ServerMain.java` | створення метрик з env, фінальна відправка на SIGTERM |
| `plant-lambda/pom.xml` | версія 1.2.0, залежність `software.amazon.awssdk:cloudwatch` |
| тести `MetricsWindowTest`, `CloudWatchRequestMetricsTest`, `FaultInjectorTest`, нові кейси `PlantHttpServerTest` | 53 тести (було 34) |
| `localstack/docker-compose.yml` | `SERVICES` += `cloudwatch,sns,sqs` |
| `loadbalancer/docker-compose.yml` | образ 1.2.0, `METRICS_*`, `FAIL_RATE`, `DELAY_MS` |
| `cloudwatch/docker-compose.yml`, `cloudwatch/grafana/**` | Grafana, data source і дашборд з файлів (`generate-dashboard.sh` генерує JSON) |
| `scripts/lab10-up.sh`, `lab10-down.sh` | підняти/зупинити все (ЛР-9 + alarm-и + Grafana) |
| `scripts/lab10-alarms.sh` | SNS → SQS, два alarm-и (ідемпотентно) |
| `scripts/lab10-stats.sh` | `GetMetricData` + розрахунок показників (awk), CSV |
| `scripts/lab10-load.sh`, `lab10-chaos.sh` | сценарії навантаження, ін'єкція збоїв |
| `docs/lab10.http`, `docs/lab10-defense.md`, `docs/lab10/` | запити для IDE, шпаргалка до захисту, знімки і CSV |

Lambda з ЛР-8 (`scripts/deploy-localstack.sh`) не змінилась: обробник той самий, метрики в ній вимкнені
(`METRICS_ENABLED` не задано). Для Lambda LocalStack сам публікує `AWS/Lambda` `Invocations` і `Errors`.

---

## 5. Хід виконання

### 5.1 Доступ до CloudWatch у LocalStack (п. 1)

До `SERVICES` у `localstack/docker-compose.yml` додано `cloudwatch,sns,sqs`, LocalStack перезапущено:

```
$ curl -s 127.0.0.1:4566/_localstack/health | tr ',' '\n' | grep -E 'cloudwatch|sns|sqs'
 "cloudwatch": "available"
 "sns": "available"
 "sqs": "available"
```

AWS CLI працює з LocalStack через `AWS_ENDPOINT_URL=http://127.0.0.1:4566` і фіктивні ключі `test`.
Перед реалізацією можливості CloudWatch у LocalStack перевірено пробними викликами (результати — у
розділі 6): `PutMetricData` з `Value`, `StatisticValues`, `Values/Counts` і `StorageResolution=1` —
працюють; `GetMetricStatistics`/`GetMetricData` з простими статистиками — працюють; перцентилі і
метрична математика — ні; alarm-и з періодом 10/30/60 с оцінюються і змінюють стан.

Весь стек: `scripts/lab10-up.sh` (≈1 хв; збирає jar з тестами, образ `1.2.0`, піднімає LocalStack,
таблицю, три екземпляри, nginx, alarm-и і Grafana).

```
$ docker logs plantshop-lb-plant-api-1-1 | grep started
{"instance":"plant-api-1","event":"started","port":8080,"version":"1.2.0","metrics":"PlantShop/PlantApi every 10s","failRate":0.0,"delayMs":0}

$ aws cloudwatch list-metrics --namespace PlantShop/PlantApi --query 'Metrics[].[MetricName,Dimensions[0].Name,Dimensions[0].Value]' --output text | sort
ClientErrors  Instance  plant-api-1      ... (по 4 ряди на кожну з 5 метрик:
ClientErrors  Instance  plant-api-2           Service=plant-api і Instance=plant-api-1..3)
ClientErrors  Instance  plant-api-3
ClientErrors  Service   plant-api
ErrorRate     Instance  plant-api-1
...
```

### 5.2 Збір і публікація (п. 2, 3)

Фрагмент `CloudWatchRequestMetrics.request(...)` — один виклик на вікно, 10 точок (5 метрик × 2 набори
вимірів), коли були запити, і 6 (лише лічильники), коли не було:

```java
for (List<Dimension> dimensions : List.of(List.of(service), List.of(instance))) {
    data.add(value("Requests", stats.requests(), StandardUnit.COUNT, dimensions, timestamp));
    data.add(value("Errors", stats.errors(), StandardUnit.COUNT, dimensions, timestamp));
    data.add(value("ClientErrors", stats.clientErrors(), StandardUnit.COUNT, dimensions, timestamp));
    if (stats.requests() > 0) {
        data.add(statistics("Latency", StatisticSet.builder()
                .sampleCount((double) stats.requests()).sum(millis(stats.latencySumNanos()))
                .minimum(millis(stats.latencyMinNanos())).maximum(millis(stats.latencyMaxNanos()))
                .build(), StandardUnit.MILLISECONDS, dimensions, timestamp));
        data.add(statistics("ErrorRate", StatisticSet.builder()
                .sampleCount((double) stats.requests()).sum(100.0 * stats.errors())
                .minimum(stats.errors() == stats.requests() ? 100.0 : 0.0)
                .maximum(stats.errors() > 0 ? 100.0 : 0.0)
                .build(), StandardUnit.PERCENT, dimensions, timestamp));
    }
}
client.putMetricData(PutMetricDataRequest.builder().namespace(config.namespace()).metricData(data).build());
```

Усі точки — з `StorageResolution=1` (висока роздільність), щоб alarm міг мати період 30 с.
Навантаження на CloudWatch: 3 екземпляри × 1 виклик / 10 с = 0,3 виклику/с за будь-якого трафіку
(на піку 8 900 req/s — так само 0,3).

### 5.3 Читання і розрахунок показників (п. 4, 5)

`scripts/lab10-stats.sh <хвилин> <період>` робить **один** `GetMetricData` з 10 запитами (`Requests`
Sum, `Errors` Sum, `ClientErrors` Sum, `Latency` Sum/SampleCount/Maximum, `ErrorRate` Average і
`Requests` Sum по кожному екземпляру) і рахує в awk:

- кількість запитів за інтервал = `Requests.Sum`; інтенсивність = `Requests.Sum / period`;
- частка помилок = `Errors.Sum / Requests.Sum × 100` (поруч — `ErrorRate.Average` для перевірки: збігається
  до сотих);
- середній час відповіді = `Latency.Sum / Latency.SampleCount` (= `Latency.Average`), максимум —
  `Latency.Maximum`.

Те саме через `GetMetricStatistics` (одна метрика, кілька статистик за виклик):

```
$ aws cloudwatch get-metric-statistics --namespace PlantShop/PlantApi --metric-name Latency \
    --dimensions Name=Service,Value=plant-api --start-time 2026-12-02T11:12:00Z --end-time 2026-12-02T11:16:00Z \
    --period 60 --statistics SampleCount Average Minimum Maximum \
    --query 'sort_by(Datapoints,&Timestamp)[].[Timestamp,SampleCount,Average,Minimum,Maximum]' --output table
|  2026-12-02T13:12:00+02:00 |  2163.0 |  251.98394267221454  |  0.012   |  303.688 |
|  2026-12-02T13:13:00+02:00 |  1990.0 |  300.6295341708543   |  300.122 |  302.455 |
|  2026-12-02T13:14:00+02:00 |  1991.0 |  300.6283782019086   |  300.12  |  302.212 |
|  2026-12-02T13:15:00+02:00 |  5490.0 |  9.754045355191257   |  0.012   |  302.314 |
```

Це фаза зі штучною затримкою 300 мс (5.5): `SampleCount` — кількість запитів за хвилину, `Average` —
середній час; у хвилинах початку і кінця фази `Minimum` = 0,012 мс (запити без затримки), `Maximum` ≈
302 мс. (Повна таблиця прогону — у 5.5.)

### 5.4 Alarm-и (п. 6)

`scripts/lab10-alarms.sh` створює SNS-топік, SQS-чергу з підпискою (raw delivery: тіло повідомлення —
JSON alarm-у) і два alarm-и на агрегатному вимірі `Service=plant-api`:

```bash
aws cloudwatch put-metric-alarm --alarm-name plant-api-high-error-rate \
  --metric-name ErrorRate --statistic Average --unit Percent --threshold 5 \
  --namespace PlantShop/PlantApi --dimensions Name=Service,Value=plant-api \
  --period 30 --evaluation-periods 2 --datapoints-to-alarm 2 \
  --comparison-operator GreaterThanThreshold --treat-missing-data notBreaching \
  --alarm-actions $TOPIC --ok-actions $TOPIC
# plant-api-high-latency: --metric-name Latency --statistic Average --threshold 200 (мс), решта та сама
```

```
|  plant-api-high-error-rate |  ErrorRate |  Average |  GreaterThanThreshold |  5.0   |  30 |  2 |  OK  |
|  plant-api-high-latency    |  Latency   |  Average |  GreaterThanThreshold |  200.0 |  30 |  2 |  OK  |
```

Вибір параметрів: поріг 5 % помилок і 200 мс (при нормі ≈0 % і <1 мс у застосунку) не дає хибних
спрацювань; «2 з 2» по 30 с — реакція ≈1 хв і відсіювання поодиноких сплесків; `notBreaching` — без
трафіку `Latency`/`ErrorRate` не надсилаються, і тиша не є інцидентом.

### 5.5 Контрольоване навантаження і збої (п. 7, 8)

`scripts/lab10-load.sh full`: `hey` у контейнері, 10 воркерів × 10 req/s (≈100 req/s) на
`http://lb/whoami`, фази по 3 хв (відновлення — 2 хв), збої вмикаються/вимикаються через `/chaos` на
всіх трьох екземплярах (`scripts/lab10-chaos.sh`), в кінці 1 хв піку без обмеження швидкості
(50 клієнтів). Час — UTC.

**Що бачив клієнт (`hey`) і що записав CloudWatch:**

| Фаза | Час (UTC) | Клієнт: відповідей, req/s | Клієнт: avg / p95, мс | Клієнт: 5xx | CloudWatch: req/s у повних періодах | CloudWatch: помилки | CloudWatch: avg у застосунку, мс |
|---|---|---|---|---|---|---|---|
| 1 норма | 11:03:55–11:06:57 | 18 000, 100,0 | 1,4 / 2,3 | 0 | 100,0 | 0 % | 0,10–0,16 |
| 2 `failRate=0.2` | 11:06:58–11:09:59 | 18 000, 100,0 | 1,4 / 1,9 | 3 551 (19,73 %) | 100,0 | 19,0–20,2 % | 0,08–0,10 |
| 3 відновлення | 11:09:59–11:12:00 | 12 000, 100,0 | 1,5 / 2,0 | 0 | 100,0 | 0 % | 0,10–0,11 |
| 4 `delayMs=300` | 11:12:01–11:15:02 | 5 970, **33,1** | **301,6 / 302,2** | 0 | **33,0–33,4** | 0 % | **300,6** |
| 5 відновлення | 11:15:03–11:17:04 | 12 000, 100,0 | 1,3 / 2,0 | 0 | 100,0 | 0 % | 0,12–0,13 |
| 6 пік, 50 клієнтів | 11:17:04–11:18:05 | 485 230, **8 086** | 6,2 / 28,2 (p99 42,9, max 234) | 0 | до **8 906** | 0 % | 0,69–0,79 |
| **Разом** | | **551 200** | | **3 551** | **551 200** запитів | **3 551** 5xx | |

Числа CloudWatch збігаються з клієнтськими **точно**: 551 200 запитів і 3 551 помилка (клієнт — сума
по фазах). Вихідна таблиця (`START=2026-12-02T11:03:30Z END=2026-12-02T11:19:00Z scripts/lab10-stats.sh 0 30`,
також `docs/lab10/full-run-30s.csv`; час — місцевий, UTC+2, початок періоду):

```
time      requests   req/s    5xx    4xx    err%  ErrRate   avg ms   max ms plant-api-1 plant-api-2 plant-api-3
13:04:00      3000   100.0      0      0    0.00     0.00     0.16      7.1        1000        1000        1000
13:04:30      3000   100.0      0      0    0.00     0.00     0.13      3.5        1000        1000        1000
13:05:00      3000   100.0      0      0    0.00     0.00     0.12      2.5        1000        1000        1000
13:05:30      3000   100.0      0      0    0.00     0.00     0.12      3.8        1000        1000        1000
13:06:00      3000   100.0      0      0    0.00     0.00     0.10      1.7        1000        1000        1000
13:06:30      2993    99.8      0      0    0.00     0.00     0.11     24.7         993        1000        1000
13:07:00      2817    93.9    560      0   19.88    19.88     0.08      1.1         944         937         936
13:07:30      3000   100.0    600      0   20.00    20.00     0.10      2.0        1000        1000        1000
13:08:00      3000   100.0    591      0   19.70    19.70     0.10      2.4        1000        1000        1000
13:08:30      3000   100.0    570      0   19.00    19.00     0.10      1.8        1000        1000        1000
13:09:00      3000   100.0    588      0   19.60    19.60     0.09      1.2        1000        1000        1000
13:09:30      3000   100.0    605      0   20.17    20.17     0.08      1.0        1000        1000        1000
13:10:00      2833    94.4     37      0    1.31     1.31     0.11      1.6         943         943         947
13:10:30      3000   100.0      0      0    0.00     0.00     0.10      1.5        1000        1000        1000
13:11:00      3000   100.0      0      0    0.00     0.00     0.11      1.4        1000        1000        1000
13:11:30      3000   100.0      0      0    0.00     0.00     0.10      3.2        1000        1000        1000
13:12:00      1167    38.9      0      0    0.00     0.00   210.51    303.7         387         390         390
13:12:30       996    33.2      0      0    0.00     0.00   300.58    302.1         333         333         330
13:13:00       993    33.1      0      0    0.00     0.00   300.63    302.5         330         330         333
13:13:30       997    33.2      0      0    0.00     0.00   300.63    301.8         333         334         330
13:14:00       990    33.0      0      0    0.00     0.00   300.59    302.2         330         330         330
13:14:30      1001    33.4      0      0    0.00     0.00   300.66    302.0         334         333         334
13:15:00      2490    83.0      0      0    0.00     0.00    21.35    302.3         833         827         830
13:15:30      3000   100.0      0      0    0.00     0.00     0.13      3.8        1000        1000        1000
13:16:00      3000   100.0      0      0    0.00     0.00     0.12      1.9        1000        1000        1000
13:16:30      3000   100.0      0      0    0.00     0.00     0.13      2.2        1000        1000        1000
13:17:00    155264  5175.5      0      0    0.00     0.00     0.79    228.0       52278       51336       51650
13:17:30    267175  8905.8      0      0    0.00     0.00     0.69     54.9       88924       89203       89048
13:18:00     63477  2115.9      0      0    0.00     0.00     0.74     54.2       20765       21437       21275

Total: 551200 requests in 30 periods (612.4 req/s), 5xx 3551 (0.64%), 4xx 0, avg 3.91 ms, max 303.7 ms
```

Спостереження:

- **Помилки** (фаза 2) не змінили ні інтенсивності, ні часу відповіді: ін'єкція відповідає 500 одразу.
  Частка 19,0–20,2 % у кожному 30-секундному періоді — біноміальний шум навколо 20 % при ~3 000 запитах.
  Перехідні періоди (13:07:00, 13:10:00) частково припадають на фазу.
- **Затримка** (фаза 4) зменшила пропускну здатність утричі при тій самій кількості клієнтів: кожен із
  10 воркерів `hey` чекає відповіді, тож `10 / 0,3 с ≈ 33 req/s` (закон Літтла: `L = λ·W`). Для
  користувачів відкритої системи (без фіксованої кількості клієнтів) це означало б навпаки зростання
  кількості одночасних запитів — те, що на практиці вичерпує пули потоків і з'єднань.
- **Час у застосунку проти часу на клієнті:** 0,1 мс проти 1,4 мс у нормі — решта — nginx, мережа
  Docker і сам `hey`. Метрика застосунку не бачить мережу і балансувальник; для «часу, який бачить
  користувач» потрібна метрика з боку nginx або синтетичні перевірки (CloudWatch Synthetics).
- **Пік:** ≈ 2 970 req/s на екземпляр (обмеження `cpus: 0.5`, як у ЛР-9), в застосунку час зріс з
  0,1 до 0,7 мс, на клієнті p95 — 28 мс: черги перед CPU-обмеженими контейнерами і nginx. Помилок 0.

### 5.6 Перехід Alarm у стан ALARM і назад (п. 8)

Час переходів — з `StateChangeTime` повідомлень SNS у черзі `plantshop-alerts-inbox`:

| Сценарій | Збій увімкнено | → ALARM | Реакція | Збій вимкнено | → OK | Відновлення |
|---|---|---|---|---|---|---|
| 20 % помилок на всіх | 11:06:58 | `plant-api-high-error-rate` 11:08:16 | 78 с | 11:09:59 | 11:12:16 | 137 с |
| +300 мс на всіх | 11:12:01 | `plant-api-high-latency` 11:13:17 | 76 с | 11:15:02 | 11:16:17 | 75 с |
| 50 % помилок лише на `plant-api-2` (загалом 16,7 %) | 11:22:11 | `plant-api-high-error-rate` 11:23:16 | 65 с | 11:24:43 | 11:26:16 | 93 с |

Реакція ≈ 2 періоди по 30 с («2 з 2») + до 10 с, поки екземпляри відправлять вікно, + до 60 с, поки
LocalStack виконає чергову перевірку (усі переходи одного alarm-у відбуваються з однаковою секундою:
`:16` для error-rate, `:17` для latency, тобто перевірка раз на хвилину від моменту створення).
Alarm на затримку не спрацював під час піку (середнє 0,7 мс), а на помилки — під час зупинки
екземпляра (5xx не було): хибних спрацювань не було.

Повідомлення, яке отримала черга (скорочено):

```json
{"AlarmName": "plant-api-high-error-rate", "AlarmDescription": "Share of 5xx responses of plant-api above 5%",
 "OldStateValue": "OK", "NewStateValue": "ALARM", "NewStateReason": "Threshold Crossed",
 "StateChangeTime": "2026-12-02T11:08:16.194Z",
 "AlarmActions": ["arn:aws:sns:us-east-1:000000000000:plantshop-alerts"],
 "Trigger": {"MetricName": "ErrorRate", "Namespace": "PlantShop/PlantApi", "Unit": "Percent", "Period": 30,
             "EvaluationPeriods": 2, "ComparisonOperator": "GreaterThanThreshold", "Threshold": 5.0,
             "TreatMissingData": "notBreaching", "Dimensions": [{"value": "plant-api", "name": "Service"}],
             "Statistic": "AVERAGE"}}
```

За прогін у черзі — 6 повідомлень: два початкові `INSUFFICIENT_DATA → OK` і по парі `OK → ALARM`,
`ALARM → OK` на кожен сценарій.

### 5.7 Графіки (п. 9)

Grafana (`http://127.0.0.1:3001`) з CloudWatch data source, у якого `endpoint` —
`http://plantshop-localstack:4566`. Data source і дашборд — файли в `cloudwatch/grafana/`
(provisioning), тож графіки відтворюються з Git. Запити — `GetMetricData` (MetricStat, точний збіг
вимірів); RPS рахується серверними виразами Grafana (`$A / $period`), бо математика CloudWatch у
LocalStack недоступна. Знімки — з прогону 5.5 (час місцевий):

**Інтенсивність запитів, загалом і по екземплярах** (100 req/s → 33 req/s під час затримки → 100):

![Requests per second](lab10/01-requests-per-second.jpg)

**Частка помилок з порогом alarm-у 5 %** (≈20 % під час фази 2):

![Error rate](lab10/02-error-rate.jpg)

**Час відповіді в застосунку з порогом 200 мс** (середній, мінімальний, максимальний; 300 мс у фазі 4):

![Response time](lab10/03-response-time.jpg)

**Відмова одного екземпляра** (5.8): `plant-api-2` зупинено о 13:20:09 і запущено о 13:21:11 — його
частка падає, решта двох беруть по 50 req/s, сума лишається 100 req/s:

![Instance down](lab10/04-instance-down-rps.jpg)

**Помилки лише на одному екземплярі** — розбивка за виміром `Instance` одразу показує винуватця:

![Error rate per instance](lab10/05-error-rate-per-instance.jpg)

### 5.8 Додатково: відмова екземпляра і збій на одному екземплярі

`DURATION=3m scripts/lab10-load.sh instance-down` (11:19:09–11:22:10): `plant-api-2` зупинено на
середню хвилину. Клієнт: 18 000 відповідей, 0 помилок (балансування з ЛР-9). CloudWatch:

```
time      requests   req/s    5xx    4xx    err%  ErrRate   avg ms   max ms plant-api-1 plant-api-2 plant-api-3
13:19:30      2999   100.0      0      0    0.00     0.00     0.13      2.2        1000        1000         999
13:20:00      3001   100.0      0      0    0.00     0.00     0.10      1.3        1282         443        1276
13:20:30      3004   100.1      0      0    0.00     0.00     0.07      1.7        1500           0        1504
13:21:00      2857    95.2      0      0    0.00     0.00     0.12     13.8        1281         293        1283
13:21:30      2999   100.0      0      0    0.00     0.00     0.11      2.0        1000        1000         999
13:22:00      2800    93.3    172      0    6.14     6.14     0.11      1.8         934         934         932
13:22:30      3000   100.0    490      0   16.33    16.33     0.09      1.8        1000        1000        1000
13:23:00      3000   100.0    512      0   17.07    17.07     0.08      1.1        1000        1000        1000
13:23:30      3000   100.0    501      0   16.70    16.70     0.08      1.3        1000        1000        1000
13:24:00      3000   100.0    511      0   17.03    17.03     0.09      1.3        1000        1000        1000

Total: 33000 requests in 13 periods (84.6 req/s), 5xx 2507 (7.60%), 4xx 0, avg 0.10 ms, max 13.8 ms
```

Зупинений екземпляр **нічого не надсилає**: для `Instance=plant-api-2` у 13:20:30 немає точки (у
таблиці 0, у Grafana — розрив). Агрегат `Service` при цьому показує норму, тож жоден alarm не
спрацьовує — так і має бути, сервіс доступний. Щоб окремо помічати «зниклий» екземпляр, потрібен
alarm на `Requests` з виміром `Instance` і `--treat-missing-data breaching` (heartbeat).

Далі 50 % помилок лише на `plant-api-2` (11:22:11–11:24:43, клієнт: 2 507 з 15 000 = 16,71 %):
агрегат 16,3–17,1 % → ALARM за 65 с; на графіку per-instance — 50 % в одного і 0 % у двох інших.

---

## 6. Проблеми і як їх вирішено (відмінності LocalStack від AWS)

1. **Немає метричної математики.** `GetMetricData` із запитом `Expression` (`100*e/r`) повертає
   `InternalError: exception while calling cloudwatch.GetMetricData: 'MetricStat'`; alarm з `--metrics`
   (вираз) створюється, але навічно лишається `INSUFFICIENT_DATA`. Рішення: метрика `ErrorRate`
   (4.1), яка дає точну частку через `Average`; відношення в звітах рахує `lab10-stats.sh` (awk), у
   Grafana — серверні вирази Grafana.
2. **Немає перцентилів.** `--extended-statistics p95` → `InternalError ... 'NoneType' object is not
   iterable` (і alarm-и на розширені статистики документовано як непідтримувані). Тому alarm на
   `Average`, а p95/p99 — з клієнта (`hey`). На реальному AWS варто надсилати `Values/Counts` і
   ставити alarm на p95/p99.
3. **Збіг вимірів «за підмножиною».** Перша версія надсилала `Service` і `Service+Instance`. Запит
   `Requests{Service=plant-api}` повернув 72 замість 36: LocalStack додав і ряди з додатковим виміром
   `Instance` (перевірено: точка `{A=a}`=1 і `{A=a,B=b}`=10 → запит `{A=a}` дає 11; в AWS — 1).
   Рішення: per-instance ряди мають лише вимір `Instance`. Така схема коректна і на AWS.
4. **`DescribeAlarmHistory` повертає неправильну історію:** описи переходів зсунуті на один крок
   відносно часу (о 11:01:16 «OK to ALARM», хоча alarm став `OK`), а останнього переходу немає.
   Надійний журнал — повідомлення SNS (5.6). З тієї ж причини на дашборді немає анотацій alarm-ів.
5. **Перевірка alarm-ів раз на хвилину від моменту створення** (усі переходи одного alarm-у мають ту
   саму секунду) і інколи на хвилину пізніше повернення в `OK` (137 с для помилок проти 75 с для
   затримки). На AWS оцінювання щохвилинне, а для періодів < 60 с — частіше.
6. **Межі періодів відраховуються від `StartTime`,** а не від годинника (`StartTime` з секундами дає
   «зсунуті» періоди). `lab10-stats.sh` вирівнює `StartTime` на період.
7. **Мітка часу точки = момент відправки.** Вікно в 10 с потрапляє в період за часом відправки, тож
   розподіл між сусідніми періодами може зсуватися до 10 с (видно в рядку 13:24:30 після рестарту
   `plant-api-2`, у якого інша фаза таймера). Суми за інтервал — точні.
8. **Grafana: `*` у значенні виміру** генерує `SEARCH()`, якого LocalStack не підтримує, тому запити
   по екземплярах перелічено явно (три запити).
9. **Час у застосунку vs у клієнта** (5.5): метрика застосунку не включає nginx і мережу; це свідоме
   рішення, яке треба враховувати, обираючи поріг.

---

## 7. Контрольні питання (для захисту)

1. *Чим namespace відрізняється від dimension?* Namespace — ізольований контейнер метрик; dimension —
   частина ідентичності конкретного ряду всередині метрики. Кожна комбінація вимірів — окремий ряд.
2. *Чому метрики надсилаються двічі?* CloudWatch не сумує ряди з різними вимірами; щоб мати і сервіс
   загалом, і розбивку, потрібні обидва набори.
3. *`GetMetricStatistics` чи `GetMetricData`?* Перший — одна метрика, кілька статистик; другий — до
   500 запитів, метрична математика, пагінація; Grafana і скрипт використовують другий.
4. *Як отримати частку помилок?* `Errors.Sum / Requests.Sum` або `ErrorRate.Average`; на AWS —
   метрична математика `100*e/r` прямо в alarm-і.
5. *Чому `StatisticValues`, а не `Value` для часу?* Клієнтська агрегація: один виклик на 10 с замість
   тисяч; CloudWatch правильно рахує `Average/Min/Max/SampleCount` по сумі вікон.
6. *Що означає «2 з 2 по 30 с»?* ALARM, коли два останні 30-секундні періоди порушують поріг;
   поодинокий сплеск не спрацює; реакція ≈ 1 хв.
7. *Навіщо `notBreaching`?* Без трафіку `Latency`/`ErrorRate` не надсилаються; відсутність даних тут
   не є збоєм. Для heartbeat-метрик — навпаки `breaching`.
8. *Як alarm повідомляє?* Дія на переході стану → SNS → підписники (у нас SQS; на AWS — email, Lambda,
   Chatbot, PagerDuty).
9. *Чому під затримкою впала інтенсивність?* Фіксовані 10 клієнтів чекають відповіді: λ = L / W =
   10 / 0,3 с ≈ 33 req/s.
10. *Чим це відрізняється від Prometheus з ЛР-7?* Push проти pull; агрегація між рядами лише за
    запитом vs будь-яка в PromQL; alarm vs PrometheusRule/Alertmanager; керований сервіс vs свій.

---

## 8. Висновки

1. **Збір метрик працює і точний.** Три екземпляри Plant API публікують у CloudWatch (LocalStack)
   кількість запитів, 5xx, 4xx, час обробки і частку помилок одним `PutMetricData` раз на 10 с.
   За 15-хвилинний прогін CloudWatch нарахував рівно стільки ж запитів (551 200) і помилок (3 551),
   скільки отримав клієнт; навантаження на API метрик не залежить від трафіку (0,3 виклику/с).
2. **Метрики читаються і обчислюються** через `GetMetricData`/`GetMetricStatistics`
   (`scripts/lab10-stats.sh`): запитів за період, req/s, частка помилок, середній і максимальний час.
3. **Alarm-и спрацьовують на штучні збої і повертаються в OK:** 20 % помилок → ALARM за 78 с,
   +300 мс → ALARM за 76 с, 50 % помилок на одному екземплярі → ALARM за 65 с; повернення в OK за
   75–137 с; повідомлення доходять SNS → SQS. Хибних спрацювань (пік, зупинка екземпляра) не було.
4. **Продуктивність.** У нормі застосунок обробляє `/whoami` за ≈0,1 мс, клієнт бачить ≈1,4 мс (nginx і
   мережа); три екземпляри по 0,5 CPU дають ≈8 900 req/s без помилок (≈2 970 на екземпляр), p95 на
   клієнті росте до 28 мс через черги перед CPU-лімітом. Вузьке місце — CPU екземплярів (і DynamoDB у
   LocalStack для `/plants`, ЛР-9), а не збір метрик.
5. **Стабільність.** Відмова одного з трьох екземплярів не дала жодної помилки (балансування з ЛР-9),
   у метриках видно лише перерозподіл 33/33/33 → 50/0/50 req/s. Збій одного екземпляра (50 % помилок)
   розмиває загальну частку до ≈17 %, але розбивка за виміром `Instance` одразу показує джерело.
   Затримка залежності при фіксованій кількості клієнтів зменшує пропускну здатність пропорційно
   (закон Літтла) — це сигнал для alarm-у на latency і для тайм-аутів.
6. **LocalStack** достатній для навчання моделі CloudWatch (метрики, статистики, alarm-и, SNS), але не
   підтримує метричну математику, перцентилі, правильну історію alarm-ів і має інше зіставлення
   вимірів; рішення в роботі (метрика `ErrorRate`, окремий вимір `Instance`) коректні й для AWS.
