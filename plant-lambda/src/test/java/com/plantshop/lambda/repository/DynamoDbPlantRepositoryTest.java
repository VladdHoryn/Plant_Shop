package com.plantshop.lambda.repository;

import com.plantshop.lambda.model.Plant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamoDbPlantRepositoryTest {

    private static final String TABLE = "plantshop-plants";

    private DynamoDbClient dynamoDb;
    private DynamoDbPlantRepository repository;

    @BeforeEach
    void setUp() {
        dynamoDb = mock(DynamoDbClient.class);
        repository = new DynamoDbPlantRepository(dynamoDb, TABLE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void saveWritesOnlyPresentAttributes() {
        when(dynamoDb.putItem(any(Consumer.class))).thenCallRealMethod();
        when(dynamoDb.putItem(any(PutItemRequest.class))).thenReturn(PutItemResponse.builder().build());

        repository.save(new Plant("1", "Ficus", null, new BigDecimal("12.50"), "2026-12-01T10:00:00Z"));

        ArgumentCaptor<PutItemRequest> captor = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamoDb).putItem(captor.capture());
        assertEquals(TABLE, captor.getValue().tableName());
        Map<String, AttributeValue> item = captor.getValue().item();
        assertEquals("1", item.get("id").s());
        assertEquals("Ficus", item.get("name").s());
        assertEquals("12.50", item.get("price").n());
        assertFalse(item.containsKey("species"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void findByIdMapsItemOrReturnsEmpty() {
        when(dynamoDb.getItem(any(Consumer.class))).thenCallRealMethod();
        when(dynamoDb.getItem(any(GetItemRequest.class)))
                .thenReturn(GetItemResponse.builder().item(Map.of(
                        "id", AttributeValue.fromS("1"),
                        "name", AttributeValue.fromS("Ficus"),
                        "price", AttributeValue.fromN("9.99"))).build())
                .thenReturn(GetItemResponse.builder().build());

        Optional<Plant> found = repository.findById("1");
        assertEquals(new Plant("1", "Ficus", null, new BigDecimal("9.99"), null), found.orElseThrow());
        assertTrue(repository.findById("2").isEmpty());

        ArgumentCaptor<GetItemRequest> captor = ArgumentCaptor.forClass(GetItemRequest.class);
        verify(dynamoDb, times(2)).getItem(captor.capture());
        assertEquals("1", captor.getAllValues().get(0).key().get("id").s());
        assertTrue(captor.getAllValues().get(0).consistentRead());
    }

    @Test
    void findAllFollowsPaginationAndSortsByCreatedAt() {
        Map<String, AttributeValue> lastKey = Map.of("id", AttributeValue.fromS("b"));
        when(dynamoDb.scan(any(ScanRequest.class)))
                .thenReturn(ScanResponse.builder()
                        .items(List.of(item("b", "2026-12-01T10:00:02Z")))
                        .lastEvaluatedKey(lastKey).build())
                .thenReturn(ScanResponse.builder()
                        .items(List.of(item("a", "2026-12-01T10:00:01Z"))).build());

        List<Plant> plants = repository.findAll();

        assertEquals(List.of("a", "b"), plants.stream().map(Plant::id).toList());
        ArgumentCaptor<ScanRequest> captor = ArgumentCaptor.forClass(ScanRequest.class);
        verify(dynamoDb, times(2)).scan(captor.capture());
        assertFalse(captor.getAllValues().get(0).hasExclusiveStartKey());
        assertEquals(lastKey, captor.getAllValues().get(1).exclusiveStartKey());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteReportsWhetherItemExisted() {
        when(dynamoDb.deleteItem(any(Consumer.class))).thenCallRealMethod();
        when(dynamoDb.deleteItem(any(DeleteItemRequest.class)))
                .thenReturn(DeleteItemResponse.builder().attributes(item("1", null)).build())
                .thenReturn(DeleteItemResponse.builder().build());

        assertTrue(repository.deleteById("1"));
        assertFalse(repository.deleteById("2"));

        ArgumentCaptor<DeleteItemRequest> captor = ArgumentCaptor.forClass(DeleteItemRequest.class);
        verify(dynamoDb, times(2)).deleteItem(captor.capture());
        assertEquals(ReturnValue.ALL_OLD, captor.getAllValues().get(0).returnValues());
    }

    @Test
    void itemMappingRoundTrips() {
        Plant plant = new Plant("1", "Monstera", "Monstera deliciosa", new BigDecimal("25.5"), "2026-12-01T10:00:00Z");
        assertEquals(plant, DynamoDbPlantRepository.fromItem(DynamoDbPlantRepository.toItem(plant)));
    }

    @Test
    void clientFactoryUsesLocalStackEndpointWhenSet() {
        try (DynamoDbClient local = DynamoDbClientFactory.fromEnvironment(
                Map.of("AWS_ENDPOINT_URL", "http://localhost.localstack.cloud:4566", "AWS_REGION", "eu-central-1"))) {
            assertEquals(URI.create("http://localhost.localstack.cloud:4566"),
                    local.serviceClientConfiguration().endpointOverride().orElseThrow());
            assertEquals("eu-central-1", local.serviceClientConfiguration().region().id());
        }
        // No endpoint assertion here: the SDK itself also reads AWS_ENDPOINT_URL from the process
        // environment (set by scripts/deploy-localstack.sh), so it is not hermetic.
        try (DynamoDbClient aws = DynamoDbClientFactory.fromEnvironment(Map.of())) {
            assertEquals(DynamoDbClientFactory.DEFAULT_REGION, aws.serviceClientConfiguration().region().id());
        }
    }

    private static Map<String, AttributeValue> item(String id, String createdAt) {
        return createdAt == null
                ? Map.of("id", AttributeValue.fromS(id), "name", AttributeValue.fromS("P" + id))
                : Map.of("id", AttributeValue.fromS(id), "name", AttributeValue.fromS("P" + id),
                "createdAt", AttributeValue.fromS(createdAt));
    }
}
