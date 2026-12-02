package com.plantshop.lambda.server;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ServerConfigTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void portDefaultsTo8080() {
        assertEquals(8080, ServerMain.port(Map.of()));
        assertEquals(9000, ServerMain.port(Map.of("PORT", " 9000 ")));
    }

    @Test
    void instanceIdComesFromTheEnvironmentOrFallsBackToTheHostname() {
        InstanceInfo named = ServerMain.instanceInfo(Map.of("INSTANCE_ID", "app-1", "APP_VERSION", "1.1.0"),
                "c0ffee", CLOCK);
        assertEquals("app-1", named.id());
        assertEquals("c0ffee", named.hostname());
        assertEquals("1.1.0", named.version());
        assertEquals(CLOCK.instant(), named.startedAt());

        InstanceInfo unnamed = ServerMain.instanceInfo(Map.of(), "c0ffee", CLOCK);
        assertEquals("c0ffee", unnamed.id());
        assertEquals("dev", unnamed.version());
    }

    @Test
    void queryStringIsDecodedAndFirstValueWins() {
        assertEquals(Map.of("a", "1", "b", "x y", "flag", ""), HttpEventMapper.query("a=1&b=x+y&&flag&a=2"));
        assertNull(HttpEventMapper.query(null));
        assertNull(HttpEventMapper.query(""));
    }

    @Test
    void emptyBodyBecomesNullAndHeadersKeepTheirFirstValue() {
        var event = HttpEventMapper.toEvent("GET", URI.create("/plants"),
                Map.of("Accept", List.of("application/json", "text/plain"), "X-Empty", List.of()), new byte[0]);

        assertNull(event.getBody());
        assertEquals(Map.of("Accept", "application/json"), event.getHeaders());
        assertEquals(false, event.getIsBase64Encoded());
    }
}
