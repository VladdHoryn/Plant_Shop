package com.plantshop.lambda.model;

import java.math.BigDecimal;

/** A plant stored in the DynamoDB table; {@code id} is the partition key. */
public record Plant(String id, String name, String species, BigDecimal price, String createdAt) {
}
