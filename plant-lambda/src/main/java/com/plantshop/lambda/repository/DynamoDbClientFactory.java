package com.plantshop.lambda.repository;

import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;
import java.util.Map;

/**
 * Builds the DynamoDB client from the Lambda environment. LocalStack injects {@code AWS_ENDPOINT_URL}
 * into the function container, so the same code talks to LocalStack locally and to real AWS without it.
 */
public final class DynamoDbClientFactory {

    static final String DEFAULT_REGION = "us-east-1";

    private DynamoDbClientFactory() {
    }

    public static DynamoDbClient fromEnvironment(Map<String, String> env) {
        String region = env.getOrDefault("AWS_REGION", DEFAULT_REGION);
        var builder = DynamoDbClient.builder()
                .httpClient(UrlConnectionHttpClient.create())
                .region(Region.of(region));
        String endpoint = env.get("AWS_ENDPOINT_URL");
        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder.build();
    }
}
