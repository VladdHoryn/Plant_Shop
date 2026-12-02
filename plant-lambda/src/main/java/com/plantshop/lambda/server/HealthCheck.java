package com.plantshop.lambda.server;

/** A dependency check behind {@code GET /health}: returns normally when healthy, throws with the reason otherwise. */
@FunctionalInterface
public interface HealthCheck {

    void check() throws Exception;
}
