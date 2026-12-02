package com.plantshop.lambda;

import com.plantshop.lambda.model.Plant;
import com.plantshop.lambda.repository.PlantRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class InMemoryPlantRepository implements PlantRepository {

    final Map<String, Plant> plants = new LinkedHashMap<>();

    @Override
    public void save(Plant plant) {
        plants.put(plant.id(), plant);
    }

    @Override
    public Optional<Plant> findById(String id) {
        return Optional.ofNullable(plants.get(id));
    }

    @Override
    public List<Plant> findAll() {
        return new ArrayList<>(plants.values());
    }

    @Override
    public boolean deleteById(String id) {
        return plants.remove(id) != null;
    }
}
