package com.plantshop.lambda.server;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a plain HTTP request into the event API Gateway would send with Lambda proxy integration,
 * so the container instances run exactly the same {@code PlantHandler} as the Lambda function of Lab 8.
 */
public final class HttpEventMapper {

    private HttpEventMapper() {
    }

    public static APIGatewayProxyRequestEvent toEvent(String method, URI uri, Map<String, List<String>> headers,
                                                      byte[] body) {
        return new APIGatewayProxyRequestEvent()
                .withHttpMethod(method)
                .withPath(uri.getPath())
                .withQueryStringParameters(query(uri.getRawQuery()))
                .withHeaders(firstValues(headers))
                .withBody(body == null || body.length == 0 ? null : new String(body, StandardCharsets.UTF_8))
                .withIsBase64Encoded(false);
    }

    static Map<String, String> query(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            params.putIfAbsent(decode(key), decode(value));
        }
        return params;
    }

    static Map<String, String> firstValues(Map<String, List<String>> headers) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headers != null) {
            headers.forEach((name, values) -> {
                if (values != null && !values.isEmpty()) {
                    result.put(name, values.getFirst());
                }
            });
        }
        return result;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
