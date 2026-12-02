# ЛР-8: шпаргалка до захисту (serverless у LocalStack)

Репозиторій: `https://github.com/VladdHoryn/Plant_Shop.git`, гілка `lab/DevOps_lab_8`.
Повний звіт і теорія: `docs/DevOps_lab_8.md`. Усі команди — у **Git Bash з кореня репозиторію**.
Kubernetes/minikube для цієї роботи не потрібні.

| Що | Значення |
|---|---|
| LocalStack | контейнер `plantshop-localstack`, образ `localstack/localstack:2026.11.1`, порт `4566` |
| Токен | `localstack/.env` → `LOCALSTACK_AUTH_TOKEN=...` (git-ignored; шаблон `localstack/.env.example`) |
| Lambda | `plantshop-plants`, `java21`, handler `com.plantshop.lambda.PlantHandler::handleRequest`, 512 МБ, 30 с |
| DynamoDB | таблиця `plantshop-plants`, ключ `id` (S), `PAY_PER_REQUEST` |
| API Gateway | REST API `plantshop-api`, stage `dev`: `GET,POST /plants`, `GET,DELETE /plants/{id}` |
| IAM | роль `plantshop-lambda-role` (+ `AWSLambdaBasicExecutionRole`, inline `plantshop-dynamodb`) |
| URL API | `$(cat localstack/.api-url)` = `http://localhost:4566/restapis/<api-id>/dev/_user_request_` |
| Сценарії | `scripts/deploy-localstack.sh` (ідемпотентний), `scripts/destroy-localstack.sh` |
| AWS CLI | 2.43.1, `aws` у Git Bash = `~/bin/aws` → `%LOCALAPPDATA%\Programs\AWSCLIV2\Amazon\AWSCLIV2\aws.exe` |

План показу: **LocalStack живий** → **розгортання одним сценарієм** → **ресурси через AWS CLI** →
**CRUD через HTTP** → **дані в DynamoDB** → **логи функції, cold vs warm** → (за бажанням) зміна коду
і повторне розгортання.

---

## 1. Підготовка (за 10 хв до захисту)

1. Запустити **Docker Desktop**, дочекатися «Engine running». minikube можна не запускати
   (`minikube stop`, якщо працює: звільнить пам'ять).
2. Змінні для ручних команд AWS CLI у цьому терміналі:
   ```bash
   export AWS_ENDPOINT_URL=http://localhost:4566 AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test \
          AWS_DEFAULT_REGION=us-east-1 AWS_PAGER="" MSYS_NO_PATHCONV=1
   ```
3. Перевірити, що токен на місці (значення не показувати):
   ```bash
   grep -c '^LOCALSTACK_AUTH_TOKEN=.\+' localstack/.env      # 1
   ```
4. Для «чистого» показу — LocalStack з нуля (стан у пам'яті зникне):
   ```bash
   docker compose -f localstack/docker-compose.yml down
   docker compose -f localstack/docker-compose.yml up -d
   docker ps --filter name=plantshop-localstack                # Up ... (healthy) через ~10 с
   ```
5. Зібрати jar заздалегідь, щоб на захисті не чекати Maven:
   ```bash
   export JAVA_HOME="/c/Users/user/.jdks/corretto-21.0.12.1"; export PATH="$JAVA_HOME/bin:$PATH"
   ./mvnw -q -f plant-lambda/pom.xml package                   # 22 тести, plant-lambda/target/plant-lambda.jar
   ```
6. Відкрити в IntelliJ `docs/lab8.http` (запити для HTTP-клієнта).

---

## 2. Демонстрація

### 2.1 LocalStack і AWS CLI (п. 1)

```bash
curl -s http://localhost:4566/_localstack/health | tr ',' '\n' | grep -E '"(lambda|apigateway|dynamodb|iam|logs|version)"'
aws --version
aws sts get-caller-identity                                    # Account 000000000000
docker ps --format '{{.Names}}  {{.Image}}  {{.Status}}'
```
Сказати: один контейнер емулює всі AWS API на порту 4566; AWS CLI іде туди через `AWS_ENDPOINT_URL`
з фіктивними ключами `test/test`; Lambda запускатиметься в окремих контейнерах через `docker.sock`.

### 2.2 Розгортання одним сценарієм (п. 3, 4, 7)

```bash
SKIP_BUILD=1 scripts/deploy-localstack.sh         # без SKIP_BUILD ще й збере + протестує jar
```
≈ 2 хв (кожен виклик `aws.exe` ≈ 3 с). Пройтися по виводу: роль → таблиця ACTIVE → функція
`java21 Active` → API і 4 методи → `add-permission` → deployment `dev` → smoke-тест `HTTP 200`.
Показати фрагменти сценарію: `create-table`, `create-function --zip-file fileb://...jar`,
`put-integration --type AWS_PROXY`, `add-permission`, `create-deployment`.

Повторний запуск того самого сценарію — нічого не дублює (ідемпотентність): ресурси шукаються через
`get-*`/`describe-*`, функція оновлюється `update-function-code`.

### 2.3 Створені ресурси через AWS CLI

```bash
aws dynamodb describe-table --table-name plantshop-plants --query 'Table.[TableName,TableStatus,KeySchema[0].AttributeName,BillingModeSummary.BillingMode]' --output text
aws lambda get-function --function-name plantshop-plants --query 'Configuration.[FunctionName,Runtime,Handler,MemorySize,Timeout,Environment.Variables.TABLE_NAME]' --output text
API=$(aws apigateway get-rest-apis --query "items[?name=='plantshop-api'].id | [0]" --output text); echo $API
aws apigateway get-resources --rest-api-id $API --query 'items[].[path,join(`,`,keys(resourceMethods || `{}`))]' --output table
aws apigateway get-integration --rest-api-id $API --http-method GET \
    --resource-id $(aws apigateway get-resources --rest-api-id $API --query "items[?path=='/plants'].id | [0]" --output text) \
    --query '[type,httpMethod,uri]' --output text
aws lambda get-policy --function-name plantshop-plants --query Policy --output text
```

### 2.4 CRUD через HTTP-клієнт (п. 5, 6)

```bash
URL=$(cat localstack/.api-url); echo $URL
curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{"name":"Monstera","species":"Monstera deliciosa","price":25.5}'
curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{"name":"Ficus","species":"Ficus elastica","price":12}'
curl -s "$URL/plants"; echo
ID=<id з відповіді>                                   # або: ID=$(curl -s "$URL/plants" | grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4)
curl -i "$URL/plants/$ID"                             # 200
curl -i -X DELETE "$URL/plants/$ID"                   # 204
curl -i "$URL/plants/$ID"                             # 404 {"status":404,"error":"Plant not found: ..."}
curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{"species":"no name"}'   # 400
curl -i -X PUT "$URL/plants/$ID" -d '{}'              # 403 Missing Authentication Token — від API Gateway, не від Lambda
```
Те саме в IntelliJ: `docs/lab8.http` (вставити URL у `@url`, запускати запити по черзі; id
підставляється автоматично).

### 2.5 Дані в DynamoDB

```bash
aws dynamodb scan --table-name plantshop-plants --query "Items[].[id.S,name.S,species.S,price.N]" --output table
aws dynamodb get-item --table-name plantshop-plants --key "{\"id\":{\"S\":\"$ID\"}}"     # порожньо після DELETE
```

### 2.6 Логи функції, cold vs warm

```bash
aws logs tail /aws/lambda/plantshop-plants --since 10m --format short | tail -20
aws logs tail /aws/lambda/plantshop-plants --since 30m --format short | grep "Init Duration"   # cold start
docker ps --format '{{.Names}}  {{.Image}}' | grep lambda       # контейнер функції з public.ecr.aws/lambda/java:21
```
На кожен виклик: `START`, наш JSON-рядок (`method`, `path`, `status`, `duration_ms`, `request_id`),
`END`, `REPORT`. Cold start: `Init Duration` ≈ 0.85 с; warm: `Duration` 1–11 мс.

### 2.7 (За бажанням) Зміна коду → повторне розгортання

Наприклад, змінити `MAX_NAME_LENGTH` у `PlantHandler` або текст помилки, потім:
```bash
scripts/deploy-localstack.sh                        # збірка + тести + update-function-code
curl -i -X POST "$URL/plants" -H 'Content-Type: application/json' -d '{}'
git checkout -- plant-lambda/                       # повернути
```
URL не змінюється: API вже існує, створюється лише новий deployment.

---

## 3. Після захисту

```bash
scripts/destroy-localstack.sh                       # видалити ресурси (або просто зупинити контейнер)
docker compose -f localstack/docker-compose.yml down
```

---

## 4. Команди, які можуть попросити

```bash
aws lambda invoke --function-name plantshop-plants --cli-binary-format raw-in-base64-out \
    --payload '{"httpMethod":"GET","path":"/plants"}' out.json && cat out.json && rm out.json   # виклик без API Gateway
aws lambda list-functions --query 'Functions[].[FunctionName,Runtime,LastModified]' --output table
aws dynamodb list-tables
aws dynamodb put-item --table-name plantshop-plants --item '{"id":{"S":"manual-1"},"name":{"S":"Cactus"}}'
curl -s "$URL/plants/manual-1"                      # запис, доданий напряму в DynamoDB, видно через API
aws apigateway get-stages --rest-api-id $API --query 'item[].[stageName,deploymentId]' --output text
aws iam get-role --role-name plantshop-lambda-role --query Role.AssumeRolePolicyDocument
aws iam get-role-policy --role-name plantshop-lambda-role --policy-name plantshop-dynamodb
curl -s "http://$API.execute-api.localhost.localstack.cloud:4566/dev/plants"      # host-based URL
```

---

## 5. Типові проблеми

| Симптом | Що робити |
|---|---|
| Контейнер LocalStack одразу `Exited (55)`, у логах «License activation failed» | немає/неправильний токен у `localstack/.env`; перевірити `grep -c ...` (§1.3), перевипустити токен на app.localstack.cloud |
| `Could not connect to the endpoint URL` | LocalStack не запущено або не healthy: `docker ps`, `docker logs plantshop-localstack` |
| Сценарій: `ClassNotFoundException ...Launcher` | Maven запущено з `MSYS_NO_PATHCONV=1`; сценарій це вже обходить, при ручній збірці — `unset MSYS_NO_PATHCONV` |
| `aws: command not found` | `~/bin/aws` відсутній; викликати `"$LOCALAPPDATA/Programs/AWSCLIV2/Amazon/AWSCLIV2/aws.exe"` |
| Перший запит довго або 502/504 | cold start JVM (+ старт контейнера); повторити через кілька секунд. Якщо стабільно — `docker logs plantshop-localstack`, `aws logs tail ...` |
| Після рестарту контейнера `ResourceNotFoundException` / старий URL не працює | стан LocalStack у пам'яті: перезапустити `scripts/deploy-localstack.sh` (api-id буде новий, URL — у `localstack/.api-url`) |
| Шляхи типу `/plants` перетворюються на `C:/Program Files/Git/plants` | `export MSYS_NO_PATHCONV=1` (§1.2) |
