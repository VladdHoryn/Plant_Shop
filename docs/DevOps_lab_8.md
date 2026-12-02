# Лабораторна робота №8. Serverless-застосунок у локальному AWS-середовищі (LocalStack)

**Дисципліна:** Технології DevOps
**Проєкт:** Plant Shop — інтернет-магазин рослин (Java 21); у цій роботі — serverless-варіант каталогу рослин
**Студент:** Горин Владислав (GitHub `VladdHoryn`)
**Репозиторій:** https://github.com/VladdHoryn/Plant_Shop, гілка `lab/DevOps_lab_8`

---

## 1. Мета роботи

Адаптувати невеликий HTTP-застосунок для виконання в **AWS Lambda**, розгорнути його в **LocalStack**
(локальному емуляторі AWS), організувати доступ через **Amazon API Gateway** і зберігати дані в
**Amazon DynamoDB**. Розгортання всіх ресурсів автоматизувати сценарієм **AWS CLI**.

Завдання:

1. Встановити та налаштувати LocalStack, AWS CLI та засоби взаємодії з локальними AWS API.
2. Створити Lambda-функцію, що реалізує обробку HTTP-запитів.
3. Створити таблицю DynamoDB для збереження даних застосунку.
4. Налаштувати API Gateway для маршрутизації HTTP-запитів до Lambda-функції.
5. Реалізувати операції створення, отримання та видалення записів.
6. Перевірити роботу застосунку HTTP-клієнтом.
7. Автоматизувати розгортання ресурсів сценарієм AWS CLI.
8. Документувати архітектуру та послідовність розгортання.

Результат: працездатний serverless-застосунок у LocalStack з HTTP API і збереженням даних у DynamoDB.

---

## 2. Теорія

### 2.1 Serverless і FaaS

**Serverless** — модель, у якій розробник не керує серверами, ОС, масштабуванням і патчами: хмара
сама виділяє обчислювальні ресурси під кожен запит, а платня береться за фактичне використання
(кількість викликів × тривалість × пам'ять), а не за час роботи машини. Простій коштує нуль.

**FaaS (Function as a Service)** — обчислювальна частина serverless: код оформлюється як **функція**,
що викликається **подією** (HTTP-запит, повідомлення в черзі, файл у S3, розклад). AWS Lambda —
FaaS у AWS. Навколо функції — керовані serverless-сервіси: API Gateway (вхід HTTP), DynamoDB (база),
S3, SQS, EventBridge тощо.

| | Мікросервіси в Kubernetes (ЛР 3–7) | Serverless (ЛР 8) |
|---|---|---|
| Одиниця розгортання | контейнер (образ) у поді | функція (jar/zip) |
| Процес | працює постійно, слухає порт | запускається на подію, порту немає |
| Масштабування | HPA/репліки, налаштовуємо самі | автоматично, по одному середовищу на паралельний запит |
| Оплата | за вузли кластера, навіть у простої | за виклики та GB·с, простій безкоштовний |
| Стан | можна тримати в пам'яті пода | функція stateless, стан — у зовнішньому сховищі |
| Мінуси | керувати кластером | cold start, ліміти часу (15 хв), vendor lock-in, складніше локально тестувати |

### 2.2 AWS Lambda: модель виконання

- **Функція** = код + конфігурація: **runtime** (тут `java21`), **handler** (тут
  `com.plantshop.lambda.PlantHandler::handleRequest`), **пам'ять** (128 МБ–10 ГБ; CPU виділяється
  пропорційно пам'яті), **timeout** (до 900 с), змінні середовища, **IAM-роль виконання**.
- **Execution environment** — ізольоване середовище (у AWS — microVM Firecracker; у LocalStack —
  Docker-контейнер з образу `public.ecr.aws/lambda/java:21`). Життєвий цикл:
  **Init** (завантаження коду, старт JVM, статичні ініціалізатори й конструктор handler'а) →
  **Invoke** (виклик `handleRequest` на кожну подію) → **Shutdown** (після простою).
- **Cold start** — перший виклик у новому середовищі: проходить фазу Init. Для Java це найдовше
  (старт JVM, завантаження класів). **Warm start** — повторний виклик у вже готовому середовищі:
  тільки Invoke. Тому дорогі об'єкти (клієнт DynamoDB, `ObjectMapper`) створюються **один раз** у
  конструкторі/статичних полях і перевикористовуються.
- **Конкурентність**: одне середовище обробляє один запит за раз; паралельні запити → нові
  середовища (нові cold start'и).
- **Stateless**: між викликами нічого не гарантовано зберігається (середовище можуть знищити
  будь-коли), тому дані — у DynamoDB, а не в пам'яті функції.
- Логи: усе, що функція пише в stdout/stderr, потрапляє в **CloudWatch Logs**, група
  `/aws/lambda/<function>`; на кожен виклик runtime додає рядки `START`/`END`/`REPORT`
  (Duration, Billed Duration, Memory, Init Duration для cold start).
- Пакет коду: zip або jar до 50 МБ при прямому завантаженні (`--zip-file`), до 250 МБ розпакованим
  (через S3), або контейнерний образ до 10 ГБ.

Способи зменшити cold start Java: менший jar і менше залежностей (тут — без Spring, легкий
HTTP-клієнт `url-connection-client`), більше пам'яті (= більше CPU), **SnapStart** (знімок
ініціалізованого середовища), GraalVM native image, provisioned concurrency.

### 2.3 Amazon API Gateway

Керований «вхідний HTTP-шлюз» перед бекендом (Lambda, HTTP-сервіс, інші AWS-сервіси).

- Два типи: **REST API** (v1, `aws apigateway`, найбагатший функціонал: ресурси, моделі, валідація,
  API keys, usage plans) і **HTTP API** (v2, `aws apigatewayv2`, простіший, дешевший, швидший).
  Тут — REST API.
- Модель REST API: **RestApi** → дерево **Resource** (`/`, `/plants`, `/plants/{id}`) → на кожному
  ресурсі **Method** (`GET`, `POST`, `DELETE`, з авторизацією `NONE`/IAM/Cognito/Lambda authorizer)
  → **Integration** (куди передати запит). Зміни стають доступними лише після **Deployment** у
  **Stage** (`dev`, `prod`): stage — це «знімок» конфігурації API з власним URL.
- **Lambda proxy integration** (`--type AWS_PROXY`): API Gateway передає функції **весь запит** як
  JSON-подію (метод, шлях, шаблон ресурсу, path/query-параметри, заголовки, тіло, `isBase64Encoded`,
  `requestContext`) і повертає клієнту те, що повернула функція: `{statusCode, headers, body}`.
  Маршрутизацію за методом/шляхом всередині виконує код функції. Сам виклик Lambda з боку API
  Gateway — завжди `POST` на `.../2015-03-31/functions/<arn>/invocations` (`--integration-http-method POST`).
- Альтернатива — **non-proxy (AWS)** інтеграція з mapping templates (VTL), де API Gateway
  перетворює запит/відповідь сам.
- Якщо для ресурсу немає методу (наприклад `PUT /plants/{id}`), API Gateway відповідає сам, не
  викликаючи Lambda: `403 {"message":"Missing Authentication Token"}`.

### 2.4 Amazon DynamoDB

Керована NoSQL-база «ключ–значення / документ» з передбачуваною затримкою на будь-якому масштабі.

- **Таблиця** складається з **items** (записів); item — набір **атрибутів** з типами `S` (рядок),
  `N` (число, передається рядком), `BOOL`, `M` (map), `L` (list), `SS/NS` тощо. Схема фіксує лише ключ.
- **Первинний ключ**: **partition key** (хеш-ключ; за його хешем дані розподіляються по партиціях) або
  **partition + sort key** (складений). Тут ключ — `id` (S), UUID, тож записи розподілено рівномірно.
- Операції: `PutItem`, `GetItem` (за повним ключем, O(1)), `DeleteItem`, `UpdateItem`, `Query` (за
  partition key, ефективно), `Scan` (читання всієї таблиці, дорого — для великих таблиць замінюють на
  Query по GSI). Відповідь `Scan` посторінкова (до 1 МБ), продовження — `LastEvaluatedKey` →
  `ExclusiveStartKey`.
- **Consistency**: читання за замовчуванням eventually consistent; `ConsistentRead=true` — strongly
  consistent (використано в `GetItem`).
- **Capacity modes**: **on-demand** (`PAY_PER_REQUEST`, оплата за запити, без планування — використано
  тут) і **provisioned** (задані RCU/WCU, автоскейлінг).
- Індекси: **GSI** (інший partition/sort key) і **LSI** (інший sort key при тому ж partition key).
- `ReturnValues=ALL_OLD` у `DeleteItem` повертає видалений item — так функція відрізняє 204 від 404
  за один запит.

### 2.5 IAM у цій схемі

- **Execution role** функції (`plantshop-lambda-role`): **trust policy** дозволяє сервісу
  `lambda.amazonaws.com` виконати `sts:AssumeRole`; **permissions policy** дозволяє
  `dynamodb:PutItem/GetItem/Scan/DeleteItem` лише на ARN таблиці `plantshop-plants` (принцип
  найменших привілеїв) + керована `AWSLambdaBasicExecutionRole` для запису логів.
- **Resource-based policy** самої функції (`aws lambda add-permission`): дозволяє принципалу
  `apigateway.amazonaws.com` викликати функцію, обмежено `--source-arn` нашого API.
- У LocalStack IAM-політики за замовчуванням **не перевіряються** (`ENFORCE_IAM` вимкнено), але ARN
  ролі обов'язковий для `create-function`, і сценарій створює ролі й політики так само, як для
  справжнього AWS.

### 2.6 LocalStack

**LocalStack** — емулятор хмари AWS, що працює в одному Docker-контейнері. Усі AWS API доступні на
одному **edge-порту 4566**; клієнт (AWS CLI, SDK, Terraform) просто направляє запити туди
(endpoint override) з фіктивними обліковими даними (`test`/`test`), акаунт — `000000000000`.

- Для Lambda LocalStack використовує Docker хоста (змонтований `/var/run/docker.sock`): кожна
  функція запускається в окремому **сусідньому контейнері** з офіційного образу runtime
  (`public.ecr.aws/lambda/java:21`), який отримує змінні `AWS_ENDPOINT_URL` та облікові дані для
  звернень назад до LocalStack.
- URL виклику REST API: `http://localhost:4566/restapis/<api-id>/<stage>/_user_request_/<path>`
  або `http://<api-id>.execute-api.localhost.localstack.cloud:4566/<stage>/<path>`
  (домен `localhost.localstack.cloud` резолвиться в `127.0.0.1`).
- Стан за замовчуванням тримається в пам'яті: після перезапуску контейнера ресурси треба створити
  заново (тому сценарій розгортання ідемпотентний і швидко відновлює все).
- З березня 2026 образ `localstack/localstack` запускається лише з **`LOCALSTACK_AUTH_TOKEN`**
  (безкоштовний план Hobby достатній). Без токена контейнер завершується з кодом 55
  «License activation failed». Токен — секрет: лише в `localstack/.env` (у `.gitignore`).
- Обмеження емуляції: не всі API і параметри реалізовано повністю; IAM за замовчуванням не
  перевіряється; продуктивність і cold start не відповідають реальним (інша ізоляція, Windows/Docker);
  `REPORT` у логах показує налаштовану, а не фактичну пам'ять.

Переваги для розробки й навчання: безкоштовно, офлайн, швидкий цикл «змінив → розгорнув → перевірив»,
жодного ризику рахунку від AWS, однакові команди для локального і реального середовища.

### 2.7 AWS CLI і endpoint

AWS CLI v2 бере облікові дані та регіон зі змінних `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`,
`AWS_DEFAULT_REGION` (або профілів `~/.aws`). Змінна **`AWS_ENDPOINT_URL`** (CLI ≥ 2.13, SDK v2)
перенаправляє всі сервіси на інший endpoint — тут `http://localhost:4566`. Тому замість обгортки
`awslocal` (Python) використовується звичайний `aws`. `--query` (JMESPath) і `--output text`
замінюють `jq`. Waiters (`aws dynamodb wait table-exists`, `aws lambda wait function-active-v2`)
блокують сценарій до готовності ресурсу.

### 2.8 Сценарій CLI vs Infrastructure as Code

Сценарій AWS CLI — **імперативний** підхід: послідовність команд «створи X, потім Y». Щоб його можна
було запускати повторно, кожен крок спершу перевіряє наявність ресурсу (get/describe) і лише тоді
створює або оновлює його (**ідемпотентність**). Декларативні інструменти — **CloudFormation/SAM**,
**Terraform**, **CDK** — описують бажаний стан, самі обчислюють різницю і видаляють зайве (як Argo CD
у ЛР-5 для Kubernetes). Для лабораторної вимагається саме сценарій CLI; у реальному проєкті його
замінив би SAM-шаблон або Terraform (з LocalStack — через `samlocal`/`tflocal`).

---

## 3. Середовище

| Компонент | Версія |
|---|---|
| ОС | Windows 11 Pro, Git Bash |
| Docker Desktop (Engine) | 29.8.0 |
| LocalStack | `localstack/localstack:2026.11.1` (ліцензія Hobby через `LOCALSTACK_AUTH_TOKEN`) |
| Lambda runtime | `java21`, образ `public.ecr.aws/lambda/java:21` |
| AWS CLI | 2.43.1 (з офіційного MSI, розпакований у `%LOCALAPPDATA%\Programs\AWSCLIV2`) |
| JDK для збірки | Amazon Corretto 21.0.12, Maven Wrapper проєкту |
| Бібліотеки | `aws-lambda-java-core` 1.4.1, `aws-lambda-java-events` 3.16.1, AWS SDK v2 2.59.14 (`dynamodb` + `url-connection-client`), Jackson 2.19.2; тести JUnit 5.12, Mockito 5.17 |

Python і Node.js на машині не встановлені, тому `awslocal`, CLI `localstack`, `samlocal` не
використовуються: LocalStack запускається через Docker Compose, а AWS CLI — напряму з
`AWS_ENDPOINT_URL`.

---

## 4. Архітектура рішення

```
                         Windows host (Git Bash)
  ┌──────────────┐   HTTP :4566    ┌───────────────── container plantshop-localstack ─────────────────┐
  │ curl / .http │ ──────────────▶ │  API Gateway (REST API "plantshop-api", stage dev)               │
  │  клієнт      │ ◀────────────── │    /plants        GET, POST    ─┐                                │
  └──────────────┘   JSON          │    /plants/{id}   GET, DELETE  ─┤ AWS_PROXY integration          │
                                   │                                 ▼                                │
  ┌──────────────┐  AWS API :4566  │  Lambda service ── invoke ──▶ ┌─────────────────────────────┐    │
  │ aws CLI      │ ──────────────▶ │  IAM, STS, CloudWatch Logs    │ container lambda-plantshop- │    │
  │ deploy script│                 │                               │ plants (public.ecr.aws/     │    │
  └──────────────┘                 │  DynamoDB table               │ lambda/java:21), JVM +      │    │
                                   │  "plantshop-plants" ◀──SDK v2─│ PlantHandler                │    │
                                   │  (key: id)    (AWS_ENDPOINT_URL)└─────────────────────────────┘   │
                                   └──────────────────────────── /var/run/docker.sock ────────────────┘
```

Потік запиту `POST /plants`:
1. Клієнт → API Gateway: `POST /restapis/<id>/dev/_user_request_/plants` з JSON-тілом.
2. API Gateway знаходить ресурс `/plants`, метод `POST`, інтеграцію `AWS_PROXY` і викликає Lambda
   `plantshop-plants`, передаючи подію `APIGatewayProxyRequestEvent`.
3. LocalStack запускає (cold) або перевикористовує (warm) контейнер функції; `PlantHandler`
   маршрутизує за методом і шляхом, валідує тіло, генерує UUID і робить `PutItem` у DynamoDB
   (через `AWS_ENDPOINT_URL`, назад у LocalStack).
4. Функція повертає `{statusCode: 201, headers: {Location...}, body: JSON}`; API Gateway віддає це клієнту.

### Код функції (`plant-lambda/`)

Окремий Maven-проєкт (не модуль кореневого `pom.xml`, тож Dockerfile і образи Kubernetes не змінено),
без Spring (швидший cold start). Збирається в один shaded jar (13.4 МБ), який Lambda приймає напряму.

| Клас | Призначення |
|---|---|
| `PlantHandler` | `RequestHandler<APIGatewayProxyRequestEvent, APIGatewayProxyResponseEvent>`: маршрутизація, валідація, JSON-відповіді, один JSON-рядок логу на запит |
| `model/Plant`, `model/PlantRequest` | records: збережений запис і тіло `POST` |
| `repository/PlantRepository` | інтерфейс сховища (у тестах — in-memory/Mockito) |
| `repository/DynamoDbPlantRepository` | `PutItem`, `GetItem` (consistent read), `Scan` з пагінацією, `DeleteItem` з `ALL_OLD` |
| `repository/DynamoDbClientFactory` | клієнт DynamoDB: регіон з `AWS_REGION`, `endpointOverride` з `AWS_ENDPOINT_URL` (LocalStack), легкий HTTP-клієнт |
| `exception/ApiException` | помилка з HTTP-статусом |

API:

| Метод і шлях | Відповідь |
|---|---|
| `POST /plants` `{"name", "species"?, "price"?}` | `201` + `Location: /plants/{id}` + створений запис; `400` — немає `name`, `name` > 100 символів, від'ємна `price`, невалідний/порожній JSON |
| `GET /plants` | `200` + масив записів (відсортовано за `createdAt`) |
| `GET /plants/{id}` | `200` + запис або `404` |
| `DELETE /plants/{id}` | `204` або `404` |
| інший метод на наявному шляху (якщо дійде до функції) | `405` + `Allow` |
| будь-яка непередбачена помилка | `500 {"error":"Internal server error"}` без деталей назовні |

Запис у DynamoDB: `{id: S, name: S, species?: S, price?: N, createdAt: S (ISO-8601)}`.

Unit-тести (22, без Docker): `PlantHandlerTest` (16: усі маршрути, коди 201/200/204/400/404/405/500,
base64-тіло, path-параметр від API Gateway) і `DynamoDbPlantRepositoryTest` (6: запити до DynamoDB
через Mockito-мок клієнта, пагінація `Scan`, мапінг, `endpointOverride`).

### Нові файли

```
plant-lambda/pom.xml                                  standalone Maven-проєкт, shaded jar
plant-lambda/src/main/java/com/plantshop/lambda/...   handler, model, repository, exception
plant-lambda/src/test/java/com/plantshop/lambda/...   22 unit-тести
localstack/docker-compose.yml                         контейнер LocalStack (порт 4566, docker.sock, healthcheck)
localstack/.env.example                               шаблон для LOCALSTACK_AUTH_TOKEN (.env — у .gitignore)
scripts/deploy-localstack.sh                          розгортання всіх ресурсів через AWS CLI
scripts/destroy-localstack.sh                         видалення всіх ресурсів
docs/lab8.http                                        запити для HTTP-клієнта IntelliJ IDEA / VS Code
docs/DevOps_lab_8.md, docs/lab8-defense.md            звіт і шпаргалка до захисту
```

---

## 5. Хід виконання

### 5.1 Встановлення інструментів (п. 1)

1. **Docker Desktop** — уже був (ЛР 3–7).
2. **AWS CLI v2.** `winget install Amazon.AWSCLI` у неінтерактивній оболонці падав (MSI потребує
   прав адміністратора), тому офіційний `AWSCLIV2.msi` (52.9 МБ, підпис «Amazon Web Services, Inc.»
   перевірено `Get-AuthenticodeSignature`) розпаковано адміністративною установкою без прав
   адміністратора:
   ```powershell
   msiexec /a AWSCLIV2.msi /qn TARGETDIR="$env:LOCALAPPDATA\Programs\AWSCLIV2"
   ```
   У Git Bash `aws` доступний через обгортку `~/bin/aws` (`exec .../aws.exe "$@"`):
   ```
   $ aws --version
   aws-cli/2.43.1 Python/3.14.10 Windows/11 exe/AMD64
   ```
3. **LocalStack** — `localstack/docker-compose.yml`:
   ```yaml
   services:
     localstack:
       image: ${LOCALSTACK_IMAGE:-localstack/localstack:2026.11.1}
       ports: ["127.0.0.1:4566:4566"]
       environment:
         LOCALSTACK_AUTH_TOKEN: ${LOCALSTACK_AUTH_TOKEN:-}
         SERVICES: lambda,apigateway,dynamodb,iam,sts,logs
         LAMBDA_RUNTIME_ENVIRONMENT_TIMEOUT: "120"
       volumes: ["/var/run/docker.sock:/var/run/docker.sock"]
       healthcheck: { test: [CMD, /opt/code/localstack/.venv/bin/python, -c, "...urlopen('http://localhost:4566/_localstack/health')"] }
   ```
   Без токена контейнер завершився з кодом 55 («License activation failed! … set the
   LOCALSTACK_AUTH_TOKEN variable»). Після створення безкоштовного акаунта токен записано в
   `localstack/.env` (git-ignored):
   ```
   $ docker compose -f localstack/docker-compose.yml up -d
   $ curl -s http://localhost:4566/_localstack/health
   {"services": {"apigateway": "available", "dynamodb": "available", "iam": "available",
    "lambda": "available", "logs": "available", "sts": "available", ...},
    "edition": "pro", "version": "2026.11.1"}
   ```
4. **Облікові дані для LocalStack** (у сценаріях експортуються автоматично):
   ```bash
   export AWS_ENDPOINT_URL=http://localhost:4566 AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test AWS_DEFAULT_REGION=us-east-1
   aws sts get-caller-identity --query Account --output text      # 000000000000
   ```

### 5.2 Lambda-функція (п. 2, 5)

Код описано в розділі 4. Збірка і тести:
```bash
./mvnw -f plant-lambda/pom.xml package
# Tests run: 16 ... PlantHandlerTest;  Tests run: 6 ... DynamoDbPlantRepositoryTest
# plant-lambda/target/plant-lambda.jar  (13 360 387 bytes)
```
Ключові рішення:
- клієнт DynamoDB і `ObjectMapper` створюються один раз на середовище (у конструкторі/статично) —
  warm-виклики їх перевикористовують;
- `endpointOverride` з `AWS_ENDPOINT_URL`: той самий jar працюватиме і в справжньому AWS (там змінної немає);
- `DeleteItem` з `ReturnValues=ALL_OLD` — 204/404 одним запитом без попереднього `GetItem`;
- помилки — JSON `{"status", "error"}`, внутрішні деталі (стек, повідомлення AWS) клієнту не віддаються.

### 5.3–5.4 DynamoDB і API Gateway (п. 3, 4) — сценарій розгортання (п. 7)

Усі ресурси створює `scripts/deploy-localstack.sh` (Git Bash). Послідовність:

| # | Крок | Команди AWS CLI |
|---|---|---|
| 1 | Збірка і тести jar (пропускається з `SKIP_BUILD=1`) | `./mvnw -f plant-lambda/pom.xml package` |
| 2 | Очікування LocalStack | `curl $AWS_ENDPOINT_URL/_localstack/health`, `aws sts get-caller-identity` |
| 3 | IAM-роль функції | `iam get-role` → `iam create-role` (trust policy для `lambda.amazonaws.com`), `iam attach-role-policy AWSLambdaBasicExecutionRole`, `iam put-role-policy` (CRUD лише на ARN таблиці) |
| 4 | Таблиця DynamoDB | `dynamodb describe-table` → `dynamodb create-table --attribute-definitions AttributeName=id,AttributeType=S --key-schema AttributeName=id,KeyType=HASH --billing-mode PAY_PER_REQUEST`, `dynamodb wait table-exists` |
| 5 | Lambda-функція | нова: `lambda create-function --runtime java21 --handler ...PlantHandler::handleRequest --role <arn> --zip-file fileb://plant-lambda.jar --memory-size 512 --timeout 30 --environment Variables={TABLE_NAME=plantshop-plants}` + `lambda wait function-active-v2`; наявна: `update-function-code` + `update-function-configuration` + `wait function-updated-v2` |
| 6 | REST API | `apigateway get-rest-apis` → `create-rest-api --name plantshop-api`; `create-resource` `/plants` і `/plants/{id}` |
| 7 | Методи та інтеграції | `put-method --authorization-type NONE` (GET/POST на `/plants`, GET/DELETE на `/plants/{id}` з `method.request.path.id=true`), `put-integration --type AWS_PROXY --integration-http-method POST --uri arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/<lambda-arn>/invocations` |
| 8 | Дозвіл API Gateway викликати функцію | `lambda add-permission --principal apigateway.amazonaws.com --source-arn arn:aws:execute-api:us-east-1:000000000000:<api-id>/*/*/*` |
| 9 | Публікація | `apigateway create-deployment --stage-name dev` |
| 10 | Smoke-тест | `curl $URL/plants` → очікується 200; URL зберігається в `localstack/.api-url` |

Сценарій **ідемпотентний**: кожен ресурс спершу шукається (`get-*`/`describe-*`), методи не
дублюються, `put-integration` перезаписує інтеграцію, дозвіл видаляється і додається знову, кожен
запуск створює новий deployment stage `dev`. Повторний запуск після зміни коду оновлює функцію;
запуск після перезапуску LocalStack (стан у пам'яті втрачено) створює все з нуля.

Вивід запуску на «чистому» LocalStack:
```
==> IAM role plantshop-lambda-role
arn:aws:iam::000000000000:role/plantshop-lambda-role
==> DynamoDB table plantshop-plants
plantshop-plants	ACTIVE
==> Lambda function plantshop-plants (java21)
plantshop-plants	java21	Active	Successful	13360387
==> API Gateway REST API plantshop-api
api id 5afvrmhhad
/plants
  GET -> plantshop-plants
  POST -> plantshop-plants
/plants/{id}
  GET -> plantshop-plants
  DELETE -> plantshop-plants
==> Allow API Gateway to invoke the function
ok
==> Deploy stage dev
a5chccuy5v
==> Smoke test GET http://localhost:4566/restapis/5afvrmhhad/dev/_user_request_/plants (first call is a Java cold start)
HTTP 200
```
Час: ≈ 130 с з нуля, ≈ 90 с повторно (без збірки). Майже весь час — запуск `aws.exe` на Windows
(≈ 3 с на виклик × ~35 викликів), самі операції LocalStack миттєві.

`scripts/destroy-localstack.sh` видаляє API, функцію, таблицю і роль.

### 5.5 Перевірка HTTP-клієнтом (п. 5, 6)

`URL=$(cat localstack/.api-url)` (= `http://localhost:4566/restapis/<api-id>/dev/_user_request_`).
Службові заголовки (`x-amzn-*`, `Date`) скорочено.

**Створення:**
```
$ curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' \
       -d '{"name":"Monstera","species":"Monstera deliciosa","price":25.5}'
HTTP/1.1 201 CREATED
Content-Type: application/json
Location: /plants/dcdcb556-a26a-47b0-8b94-497e5345c598

{"id":"dcdcb556-a26a-47b0-8b94-497e5345c598","name":"Monstera","species":"Monstera deliciosa","price":25.5,"createdAt":"2026-12-02T09:35:32.321067962Z"}

$ curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{"name":"Ficus","species":"Ficus elastica","price":12}'
HTTP/1.1 201 CREATED
```

**Отримання списку і одного запису:**
```
$ curl -i "$URL/plants"
HTTP/1.1 200 OK
[{"id":"dcdcb556-...","name":"Monstera",...},{"id":"93080de8-...","name":"Ficus","species":"Ficus elastica","price":12,...}]

$ curl -i "$URL/plants/dcdcb556-a26a-47b0-8b94-497e5345c598"
HTTP/1.1 200 OK
{"id":"dcdcb556-a26a-47b0-8b94-497e5345c598","name":"Monstera","species":"Monstera deliciosa","price":25.5,...}
```

**Видалення:**
```
$ curl -i -X DELETE "$URL/plants/dcdcb556-a26a-47b0-8b94-497e5345c598"
HTTP/1.1 204 NO CONTENT

$ curl -i "$URL/plants/dcdcb556-a26a-47b0-8b94-497e5345c598"
HTTP/1.1 404 NOT FOUND
{"status":404,"error":"Plant not found: dcdcb556-a26a-47b0-8b94-497e5345c598"}

$ curl -i -X DELETE "$URL/plants/dcdcb556-a26a-47b0-8b94-497e5345c598"
HTTP/1.1 404 NOT FOUND
```

**Помилки валідації і маршрутизації:**
```
$ curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{"species":"no name"}'
HTTP/1.1 400 BAD REQUEST
{"status":400,"error":"Field 'name' is required"}

$ curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{bad json'
HTTP/1.1 400 BAD REQUEST
{"status":400,"error":"Invalid JSON body: Unexpected character ('b' (code 98)): was expecting double-quote to start field name"}

$ curl -i -X PUT "$URL/plants/dcdcb556-..." -d '{}'          # методу PUT в API Gateway немає
HTTP/1.1 403 FORBIDDEN
x-amzn-ErrorType: MissingAuthenticationTokenException
{"message":"Missing Authentication Token"}
```
Останній запит до Lambda не дійшов: відповів сам API Gateway, як і в справжньому AWS.

Той самий API доступний і за host-based URL:
```
$ curl -s http://5afvrmhhad.execute-api.localhost.localstack.cloud:4566/dev/plants
[{"id":"93080de8-f3d1-4449-9e74-ca67b5da4ae2","name":"Ficus",...}]
```

**Дані в DynamoDB** (після видалення лишився один запис):
```
$ aws dynamodb scan --table-name plantshop-plants --query "Items[].[id.S,name.S,price.N]" --output table
---------------------------------------------------------
|                         Scan                          |
+---------------------------------------+--------+------+
|  93080de8-f3d1-4449-9e74-ca67b5da4ae2 |  Ficus |  12  |
+---------------------------------------+--------+------+
```

Ті самі запити є в `docs/lab8.http` для вбудованого HTTP-клієнта IntelliJ IDEA (id створеного
запису підставляється в наступні запити автоматично).

### 5.6 Логи і cold start

```
$ aws logs tail /aws/lambda/plantshop-plants --since 15m --format short
... REPORT RequestId: 1f8f8f41-...  Duration: 193.72 ms  Billed Duration: 194 ms  Memory Size: 512 MB  Init Duration: 853.40 ms
... START RequestId: 37b2d593-... Version: $LATEST
... {"method":"DELETE","path":"/plants/dcdcb556-...","status":404,"duration_ms":8,"request_id":"37b2d593-..."}
... END RequestId: 37b2d593-...
... REPORT RequestId: 37b2d593-...  Duration: 10.14 ms  Billed Duration: 11 ms  Memory Size: 512 MB
```

| Виклик | Тривалість у функції | Повний HTTP-запит (curl) |
|---|---|---|
| Cold start (перший після створення) | Init 853 мс + Invoke 194 мс (JVM, класи SDK, перше з'єднання) | кілька секунд (ще й старт контейнера) |
| Warm `POST`/`GET`/`DELETE` | 1–11 мс | ≈ 0.24 с (накладні витрати LocalStack + Docker Desktop) |

Контейнери під час роботи: `plantshop-localstack` ≈ 770 МіБ, контейнер функції
`plantshop-localstack-lambda-plantshop-plants-…` ≈ 134 МіБ. Після простою LocalStack зупиняє
контейнер функції; наступний виклик — знову cold start.

---

## 6. Проблеми і як їх вирішено

| Проблема | Причина | Рішення |
|---|---|---|
| `winget install Amazon.AWSCLI` завершувався з помилкою | MSI ставиться для всієї машини й потребує UAC, якого немає в неінтерактивній оболонці | офіційний MSI (підпис перевірено) розпаковано `msiexec /a ... TARGETDIR=%LOCALAPPDATA%\...` без прав адміністратора; обгортка `~/bin/aws` |
| LocalStack завершується з кодом 55 «License activation failed» | з березня 2026 образ вимагає `LOCALSTACK_AUTH_TOKEN` | безкоштовний акаунт Hobby, токен у `localstack/.env` (git-ignored) |
| Токен опинився в `localstack/.env.example`, який не ігнорується Git | шаблон відредаговано замість копії | до коміту файл перейменовано на `.env`, шаблон відновлено порожнім; `git check-ignore` підтверджує ігнорування |
| `mvnw`: `ClassNotFoundException: ...plexus.classworlds.launcher.Launcher` у сценарії | `export MSYS_NO_PATHCONV=1` (потрібен для аргументів AWS CLI на кшталт `/plants`) вимикає перетворення шляхів, а Maven Wrapper передає Java classpath у форматі Git Bash | збірка запускається через `env -u MSYS_NO_PATHCONV ./mvnw ...` |
| Тест `clientFactoryUsesLocalStackEndpointWhenSet` падав лише при запуску зі сценарію | AWS SDK v2 сам читає `AWS_ENDPOINT_URL` з оточення процесу, тож перевірка «без override» не герметична | прибрано залежну від оточення перевірку, лишилися перевірки явного override і регіону |
| `$3: unbound variable` у сценарії | `set -u` і необов'язковий аргумент функції | `${3:-}` |
| Контейнер LocalStack `unhealthy`, хоча працює | в образі немає `curl`/`wget` | healthcheck через Python самого LocalStack (`/opt/code/localstack/.venv/bin/python -c urllib...`) |
| Розгортання триває 1.5–2 хв | кожен запуск `aws.exe` на Windows ≈ 3 с | прийнятно; ресурси й так створюються за секунди; можна зменшити кількість викликів або використати SAM/Terraform |

---

## 7. Контрольні питання (для захисту)

1. **Що таке serverless і чим він відрізняється від контейнерів у Kubernetes?** Немає керування
   серверами й масштабуванням, оплата за виклики, функції запускаються на подію і stateless; у K8s
   процеси працюють постійно, масштабуванням і кластером керуємо самі (див. таблицю в 2.1).
2. **Що таке cold start і як його зменшити?** Перший виклик у новому середовищі виконує фазу Init
   (старт JVM, завантаження класів, конструктор). Тут Init = 853 мс, warm-виклики 1–11 мс. Зменшити:
   менший пакет і без важких фреймворків, ініціалізація клієнтів поза handler'ом, більше пам'яті
   (більше CPU), SnapStart, provisioned concurrency, GraalVM native.
3. **Чому клієнт DynamoDB створюється в конструкторі, а не в `handleRequest`?** Конструктор
   виконується один раз на середовище (Init); warm-виклики перевикористовують клієнт і пул з'єднань.
4. **Що таке Lambda proxy integration?** API Gateway передає функції весь HTTP-запит як JSON-подію і
   віддає клієнту `{statusCode, headers, body}` з відповіді функції; маршрутизацію і валідацію
   виконує код. Сам виклик Lambda — завжди `POST .../invocations`.
5. **Навіщо `create-deployment` і stage?** Зміни ресурсів/методів REST API не діють, доки не
   розгорнуті в stage; stage (`dev`) — знімок конфігурації з власним URL (можна мати `dev` і `prod`).
6. **Навіщо `lambda add-permission`?** Це resource-based policy функції: дозволяє сервісу
   `apigateway.amazonaws.com` (лише з нашого API, `--source-arn`) викликати функцію. Execution role,
   навпаки, визначає, що може робити сама функція (DynamoDB, логи).
7. **Чому PUT повертає 403, а не 405?** Методу PUT в API Gateway не створено, тому запит до Lambda не
   доходить; API Gateway для невідомого методу/ресурсу відповідає `403 Missing Authentication Token`.
   405 з заголовком `Allow` повертає сама функція, якщо метод дійшов до неї.
8. **Partition key, Scan vs Query.** За хешем partition key дані розподіляються по партиціях;
   `GetItem`/`Query` за ключем — ефективні, `Scan` читає всю таблицю (тут прийнятно для невеликого
   каталогу; для великих — `Query` по GSI і пагінація). `Scan` повертає до 1 МБ, далі — `LastEvaluatedKey`.
9. **On-demand vs provisioned.** `PAY_PER_REQUEST` — оплата за кожен запит, без планування ємності;
   provisioned — заздалегідь задані RCU/WCU (дешевше при стабільному навантаженні).
10. **Як функція в LocalStack знаходить DynamoDB?** LocalStack передає в контейнер функції
    `AWS_ENDPOINT_URL`; `DynamoDbClientFactory` ставить його як `endpointOverride`. У справжньому AWS
    змінної немає — SDK іде на `dynamodb.<region>.amazonaws.com`.
11. **Як LocalStack запускає Lambda?** Через змонтований `docker.sock` створює окремий контейнер з
    образу runtime (`public.ecr.aws/lambda/java:21`), кладе туди код і викликає handler через Runtime API.
12. **Чим сценарій CLI гірший за IaC?** Він імперативний: ідемпотентність і видалення зайвого треба
    писати вручну; CloudFormation/SAM/Terraform декларативні — описують стан, рахують diff, вміють
    відкат і видалення.
13. **Що LocalStack не емулює точно?** IAM за замовчуванням не перевіряється, продуктивність і cold
    start інші, частина API/параметрів неповна, стан у пам'яті (зникає після рестарту), пам'ять у
    `REPORT` — налаштована, а не фактична.
14. **Де зберігається секрет (auth token) і чому не в Git?** У `localstack/.env`, який у `.gitignore`;
    у репозиторії — лише порожній шаблон `.env.example`. Як і `plantshop-secret`/`grafana-admin` у
    ЛР 5–7: секрети не потрапляють у Git.

---

## 8. Висновки

Каталог рослин Plant Shop перенесено в serverless-модель: Java 21 Lambda-функція `plantshop-plants`
за REST API в API Gateway зберігає записи в DynamoDB, і все це працює локально в LocalStack
2026.11.1 без акаунта AWS. Операції створення, отримання (списку й одного запису) і видалення
перевірено curl і HTTP-клієнтом IDE, коректні також коди помилок (400, 404, 403 від API Gateway).
Усі ресурси (IAM-роль, таблиця, функція, API, дозвіл, stage) створює один ідемпотентний сценарій
AWS CLI, який після перезапуску LocalStack відтворює середовище за ~2 хв.

Порівняно з мікросервісами в Kubernetes (ЛР 3–7) serverless прибирає керування кластером,
репліками й простоєм, але приносить cold start (тут ≈ 0.85 с Init для JVM), обмеження на stateless і
прив'язку до сервісів AWS; LocalStack дозволяє безпечно і безкоштовно відпрацювати весь цикл
розгортання перед справжньою хмарою.
