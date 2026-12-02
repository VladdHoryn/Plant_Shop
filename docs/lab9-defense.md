# ЛР-9: шпаргалка до захисту (балансування навантаження, nginx + Docker Compose)

Репозиторій: `https://github.com/VladdHoryn/Plant_Shop.git`, гілка `lab/DevOps_lab_9`.
Повний звіт і теорія: `docs/DevOps_lab_9.md`. Усі команди — у **Git Bash з кореня репозиторію**.
Kubernetes/minikube не потрібні. На Windows використовувати **`127.0.0.1`, а не `localhost`**
(`localhost` спершу пробує IPv6 і додає ≈210 мс до кожного запиту).

| Що | Значення |
|---|---|
| Точка входу | nginx `lb`, `http://127.0.0.1:8100` (`nginx:1.30-alpine`, конфіг `loadbalancer/nginx/nginx.conf`) |
| Екземпляри | `plant-api-1..3` (образ `plantshop/plant-api:1.1.0`), напряму `127.0.0.1:8101..8103`; кожен `cpus: 0.5`, `mem_limit: 256m` |
| Endpoint-и | `GET /health`, `GET /whoami`, `POST/GET /plants`, `GET/DELETE /plants/{id}`; заголовок `X-Instance-Id` |
| Дані | DynamoDB-таблиця `plantshop-plants` у LocalStack (`plantshop-localstack:4566`), спільна для всіх |
| Compose | `loadbalancer/docker-compose.yml` (проєкт `plantshop-lb`), мережа `plantshop-localstack_default` (з `localstack/docker-compose.yml`) |
| Сценарії | `scripts/lab9-up.sh`, `lab9-down.sh`, `lab9-traffic.sh`, `lab9-compare.sh` |

План показу: **стек піднятий** → **кожен екземпляр повертає свій id, `/health`** → **розподіл запитів** →
**зупинка екземпляра під трафіком** → **повернення** → **без балансувальника** → **порівняння під
навантаженням** → (за бажанням) ваги, `pause`, відмова DynamoDB.

Скорочення для цього терміналу:

```bash
alias dc='docker compose -f loadbalancer/docker-compose.yml'
```

---

## 1. Підготовка (за 10 хв до захисту)

1. Запустити **Docker Desktop** («Engine running»). `minikube stop`, якщо працює.
2. Перевірити токен LocalStack (значення не друкувати): `grep -c '^LOCALSTACK_AUTH_TOKEN=.\+' localstack/.env` → `1`.
3. Підняти все одним сценарієм (≈30 с; зі збіркою і тестами ≈1 хв):
   ```bash
   scripts/lab9-up.sh
   ```
   В кінці — 4 контейнери `healthy` і 6 відповідей `/whoami` по колу `plant-api-1/2/3`.
4. Заздалегідь стягнути генератор навантаження: `docker pull williamyeh/hey`.
5. Відкрити **другий термінал** для журналу nginx:
   ```bash
   docker compose -f loadbalancer/docker-compose.yml logs -f --no-log-prefix lb
   ```
6. Додати пару рослин, щоб `/plants` не був порожнім:
   ```bash
   for n in Monstera Ficus Aloe; do curl -s -X POST 127.0.0.1:8100/plants -H 'Content-Type: application/json' -d "{\"name\":\"$n\",\"price\":10}"; echo; done
   ```

---

## 2. Демонстрація

### 2.1 Контейнери та конфігурація (п. 1–3)

```bash
dc ps                                   # lb + plant-api-1..3, всі (healthy)
docker image ls plantshop/plant-api     # контейнеризований застосунок ЛР-8
cat plant-lambda/Dockerfile
sed -n '/upstream plant_api/,/^    }/p' loadbalancer/nginx/nginx.conf
```

Пояснити: той самий Lambda-обробник з ЛР-8, обгорнутий у HTTP-сервер; три екземпляри; nginx —
єдина точка входу; DynamoDB лишається в LocalStack.

### 2.2 Ідентифікатор екземпляра і /health (п. 2, 4)

```bash
curl -s 127.0.0.1:8101/whoami; echo     # plant-api-1
curl -s 127.0.0.1:8102/whoami; echo     # plant-api-2
curl -s 127.0.0.1:8103/whoami; echo     # plant-api-3
curl -i 127.0.0.1:8100/health           # 200 {"status":"UP"} + X-Instance-Id + X-Upstream
for i in 1 2 3 4 5 6; do curl -s -o /dev/null -w '%header{x-instance-id}  %header{x-upstream}\n' 127.0.0.1:8100/whoami; done
```

### 2.3 Розподіл серії запитів (п. 5)

```bash
scripts/lab9-traffic.sh 300                                    # ≈ 100 / 100 / 100
scripts/lab9-traffic.sh 90 http://127.0.0.1:8100/plants        # з DynamoDB, теж по 1/3
```

З боку nginx:

```bash
dc logs --no-log-prefix lb | grep -o 'upstream=[^ ]*' | sort | uniq -c
```

### 2.4 Вивести екземпляр із роботи (п. 6)

Термінал 1 — живий потік відповідей:

```bash
LIVE=1 DELAY=0.3 scripts/lab9-traffic.sh 200
```

Термінал 3 (або між рядками) — зупинити екземпляр:

```bash
dc stop plant-api-2
dc ps                                   # plant-api-2 відсутній
```

Що показати:
- у потоці **немає помилок**, один запит ≈1000 мс (nginx чекав `proxy_connect_timeout 1s` і повторив на
  іншому екземплярі), далі тільки `plant-api-1` і `plant-api-3`;
- у журналі nginx: `upstream timed out ... while connecting`, рядок з `ustatus=504, 200`, а за кілька
  секунд `plant-api-2 could not be resolved` — nginx прибрав його за DNS.

### 2.5 Відновити екземпляр (п. 7)

```bash
dc start plant-api-2
```

Через ≈2 с `plant-api-2` знову з'являється в потоці (`resolve` знаходить його в DNS, можливо з новою IP).
`dc ps` покаже `healthy` трохи пізніше (healthcheck кожні 5 с) — відкритий nginx не чекає `/health`.

### 2.6 Без балансувальника (п. 8, доступність)

```bash
LIVE=1 DELAY=0.3 scripts/lab9-traffic.sh 100 http://127.0.0.1:8101/whoami   # напряму в plant-api-1
dc stop plant-api-1        # у потоці: 000 (no answer) на кожен запит, поки не:
dc start plant-api-1
```

Підсумок порівняння: з балансувальником — 0 помилок; без — сервіс недоступний увесь час простою
(в репетиції 17 помилок з 250 за 23 с).

### 2.7 Порівняння під навантаженням (п. 8, продуктивність)

```bash
C=60 scripts/lab9-compare.sh /whoami      # ≈ 4 600 vs 8 400 req/s, p95 ≈ 80 vs 40 мс
scripts/lab9-compare.sh /plants           # ≈ 145 vs 150 req/s: вузьке місце DynamoDB у LocalStack
```

Під час навантаження у другому терміналі: `docker stats --no-stream` — один екземпляр упирається в
50% (ліміт `cpus: 0.5`), з балансувальником усі три по 50%; для `/plants` завантажений LocalStack.

### 2.8 (За бажанням) Ваги, зависання, відмова залежності

Ваги без перезапуску:

```bash
sed -i 's#\(server plant-api-3:8080 resolve max_fails=1 fail_timeout=10s\);#\1 weight=3;#' loadbalancer/nginx/nginx.conf
dc exec lb nginx -t && dc exec lb nginx -s reload
scripts/lab9-traffic.sh 100                # 20 / 20 / 60
sed -i 's#fail_timeout=10s weight=3;#fail_timeout=10s;#' loadbalancer/nginx/nginx.conf && dc exec lb nginx -s reload
git status --short loadbalancer/           # має бути порожньо
```

Зависання замість падіння (5-секундні запити раз на ≈15 с, але без помилок):

```bash
LIVE=1 DELAY=0.3 scripts/lab9-traffic.sh 150 &
dc pause plant-api-3;  # ... 30 с ...
dc unpause plant-api-3
```

Відмова спільної залежності:

```bash
docker pause plantshop-localstack
curl -i 127.0.0.1:8101/health              # 503 DOWN через 2 с: "dynamodb: ... timeout"
curl -s -o /dev/null -w '%{http_code} %{time_total}\n' 127.0.0.1:8100/plants   # 504 через 10 с
docker unpause plantshop-localstack
```

---

## 3. Після захисту

```bash
scripts/lab9-down.sh          # зупинити nginx і екземпляри
scripts/lab9-down.sh --all    # і LocalStack (стан DynamoDB втрачається)
```

---

## 4. Команди, які можуть попросити

| Питання | Команда |
|---|---|
| Хто відповів на запит? | `curl -si 127.0.0.1:8100/whoami \| grep -i -e x-instance -e x-upstream` |
| Стан екземплярів | `dc ps`, `docker inspect -f '{{.State.Health.Status}}' plantshop-lb-plant-api-1-1` |
| Логи екземпляра | `dc logs --tail 20 plant-api-2` (JSON-рядок на запит з полем `instance`) |
| IP екземплярів | `docker network inspect plantshop-localstack_default -f '{{range .Containers}}{{.Name}} {{.IPv4Address}}{{"\n"}}{{end}}'` |
| DNS зсередини nginx | `dc exec lb nslookup plant-api-2 127.0.0.11` |
| Перевірити конфіг nginx | `dc exec lb nginx -t` |
| Змінити алгоритм | розкоментувати `least_conn;` у `upstream`, `dc exec lb nginx -s reload` |
| Масштабувати до 4 | додати `plant-api-4` у compose і `server plant-api-4:8080 resolve ...;` у nginx, `dc up -d` + reload |
| Дані в DynamoDB | `aws dynamodb scan --table-name plantshop-plants --query 'Items[].name.S'` (env з `scripts/lab9-up.sh`) |
| Тести | `./mvnw -f plant-lambda/pom.xml test` (34 тести) |

---

## 5. Типові проблеми

| Симптом | Причина / що робити |
|---|---|
| `lab9-up.sh`: LocalStack exit 55 | немає `LOCALSTACK_AUTH_TOKEN` у `localstack/.env` |
| `network plantshop-localstack_default not found` | спершу LocalStack: `docker compose -f localstack/docker-compose.yml up -d` (сценарій робить це сам) |
| `/health` 503, `/plants` 500 | таблиці немає (LocalStack перезапускався, стан у пам'яті) — перезапустити `scripts/lab9-up.sh` |
| Кожен запит ≈200 мс | у URL `localhost` замість `127.0.0.1` |
| Після `dc up` з новим образом один екземпляр кілька секунд не отримує запитів | нова IP, nginx перерезолвить за ≤5 с |
| `docker build ... path "/d/..." not found` | у терміналі експортовано `MSYS_NO_PATHCONV=1`: `unset MSYS_NO_PATHCONV` |
