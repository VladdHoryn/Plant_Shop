package com.plantshop.lambda.model;

import java.math.BigDecimal;

/** Body of {@code POST /plants}. */
public record PlantRequest(String name, String species, BigDecimal price) {
}
