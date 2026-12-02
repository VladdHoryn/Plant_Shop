package com.plantshop.lambda.server;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

import java.time.Duration;

/** The instance is healthy only while its table in DynamoDB (LocalStack) is reachable and ACTIVE. */
public class DynamoDbHealthCheck implements HealthCheck {

    static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final DynamoDbClient dynamoDb;
    private final String tableName;

    public DynamoDbHealthCheck(DynamoDbClient dynamoDb, String tableName) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
    }

    @Override
    public void check() {
        TableStatus status = dynamoDb.describeTable(r -> r.tableName(tableName)
                        .overrideConfiguration(c -> c.apiCallTimeout(TIMEOUT)))
                .table()
                .tableStatus();
        if (status != TableStatus.ACTIVE) {
            throw new IllegalStateException("Table " + tableName + " is " + status);
        }
    }
}
