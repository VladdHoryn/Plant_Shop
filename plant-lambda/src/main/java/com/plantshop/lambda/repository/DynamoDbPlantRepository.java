package com.plantshop.lambda.repository;

import com.plantshop.lambda.model.Plant;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Stores plants as plain DynamoDB items via the low-level client (no reflection-based mapper). */
public class DynamoDbPlantRepository implements PlantRepository {

    static final String ID = "id";
    static final String NAME = "name";
    static final String SPECIES = "species";
    static final String PRICE = "price";
    static final String CREATED_AT = "createdAt";

    private final DynamoDbClient dynamoDb;
    private final String tableName;

    public DynamoDbPlantRepository(DynamoDbClient dynamoDb, String tableName) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
    }

    @Override
    public void save(Plant plant) {
        dynamoDb.putItem(r -> r.tableName(tableName).item(toItem(plant)));
    }

    @Override
    public Optional<Plant> findById(String id) {
        GetItemResponse response = dynamoDb.getItem(r -> r.tableName(tableName)
                .key(Map.of(ID, AttributeValue.fromS(id)))
                .consistentRead(true));
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(fromItem(response.item()));
    }

    @Override
    public List<Plant> findAll() {
        List<Plant> plants = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder request = ScanRequest.builder().tableName(tableName);
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            ScanResponse page = dynamoDb.scan(request.build());
            page.items().forEach(item -> plants.add(fromItem(item)));
            startKey = page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty()
                    ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        plants.sort(Comparator.comparing(Plant::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(Plant::id));
        return plants;
    }

    @Override
    public boolean deleteById(String id) {
        DeleteItemResponse response = dynamoDb.deleteItem(r -> r.tableName(tableName)
                .key(Map.of(ID, AttributeValue.fromS(id)))
                .returnValues(ReturnValue.ALL_OLD));
        return response.hasAttributes() && !response.attributes().isEmpty();
    }

    static Map<String, AttributeValue> toItem(Plant plant) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(ID, AttributeValue.fromS(plant.id()));
        item.put(NAME, AttributeValue.fromS(plant.name()));
        if (plant.species() != null) {
            item.put(SPECIES, AttributeValue.fromS(plant.species()));
        }
        if (plant.price() != null) {
            item.put(PRICE, AttributeValue.fromN(plant.price().toPlainString()));
        }
        if (plant.createdAt() != null) {
            item.put(CREATED_AT, AttributeValue.fromS(plant.createdAt()));
        }
        return item;
    }

    static Plant fromItem(Map<String, AttributeValue> item) {
        AttributeValue price = item.get(PRICE);
        return new Plant(
                string(item, ID),
                string(item, NAME),
                string(item, SPECIES),
                price == null ? null : new BigDecimal(price.n()),
                string(item, CREATED_AT));
    }

    private static String string(Map<String, AttributeValue> item, String key) {
        AttributeValue value = item.get(key);
        return value == null ? null : value.s();
    }
}
