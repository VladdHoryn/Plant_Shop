package com.plantshop.lambda.repository;

import com.plantshop.lambda.model.Plant;

import java.util.List;
import java.util.Optional;

public interface PlantRepository {

    void save(Plant plant);

    Optional<Plant> findById(String id);

    List<Plant> findAll();

    /** @return {@code true} if an item with this id existed and was deleted */
    boolean deleteById(String id);
}
