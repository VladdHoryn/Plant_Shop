package com.plantshop.lambda.server;

import java.time.Instant;

/** Identity of one running instance: returned by {@code /whoami} and sent in every {@code X-Instance-Id} header. */
public record InstanceInfo(String id, String hostname, String version, Instant startedAt) {
}
