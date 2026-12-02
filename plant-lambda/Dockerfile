# Lab 9: the Lab 8 Plant API as a container (HTTP server around the same Lambda handler).
# The jar is built on the host first (scripts/lab9-up.sh does it):
#   ./mvnw -f plant-lambda/pom.xml package
#   docker build -t plantshop/plant-api:1.2.0 plant-lambda
FROM eclipse-temurin:21-jre-alpine

ARG APP_VERSION=1.2.0
ENV APP_VERSION=${APP_VERSION} \
    PORT=8080 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+UseSerialGC -XX:TieredStopAtLevel=1"

RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --chown=app:app target/plant-lambda.jar app.jar
USER app

EXPOSE 8080
# /health checks DynamoDB too; busybox wget exits non-zero on 503
HEALTHCHECK --interval=5s --timeout=3s --start-period=20s --retries=3 \
    CMD wget -q -O /dev/null http://localhost:8080/health || exit 1

# exec form: java is PID 1 and receives SIGTERM from docker stop (graceful shutdown)
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
