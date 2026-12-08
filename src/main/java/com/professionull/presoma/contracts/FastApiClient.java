package com.professionull.presoma.contracts;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class FastApiClient {
    private final HttpClient transport;
    private final RestClient.Builder http;
    private final Duration readTimeout;
    private final URI endpoint;
    private final ObjectMapper json;
    private final String stage;

    FastApiClient(String baseUrl, String path, String stage, Duration connectTimeout, Duration readTimeout,
                  ObjectMapper json) {
        URI base = URI.create(baseUrl);
        if ((!"http".equals(base.getScheme()) && !"https".equals(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("OCR_BASE_URL must be an HTTP(S) base URL");
        }
        if (connectTimeout.toMillis() <= 0 || readTimeout.toMillis() <= 0) {
            throw new IllegalArgumentException(stage + " timeouts must be at least one millisecond");
        }
        this.transport = HttpClient.newBuilder().connectTimeout(connectTimeout).version(HttpClient.Version.HTTP_1_1).build();
        this.http = RestClient.builder();
        this.readTimeout = readTimeout;
        this.endpoint = URI.create(baseUrl.replaceFirst("/+$", "") + path);
        this.json = json;
        this.stage = stage;
    }

    JsonNode postWithRetry(MediaType contentType, Object requestBody, Instant deadline) {
        try {
            return post(contentType, requestBody, deadline);
        } catch (Failure failure) {
            if (!failure.getMessage().equals(stage + "_HTTP_502") && !failure.getMessage().equals(stage + "_HTTP_504")) {
                throw failure;
            }
            return post(contentType, requestBody, deadline);
        }
    }

    JsonNode post(MediaType contentType, Object requestBody, Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        Duration limit = readTimeout.compareTo(remaining) < 0 ? readTimeout : remaining;
        if (limit.compareTo(Duration.ofMillis(1)) < 0) {
            throw failure("TIMEOUT");
        }
        var requests = new JdkClientHttpRequestFactory(transport);
        requests.setReadTimeout(limit);
        var client = http.clone().requestFactory(requests).build();
        long started = System.nanoTime();
        String body;
        try {
            body = client.post().uri(endpoint)
                    .contentType(contentType)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .onStatus(status -> status.value() != 200, (request, response) -> {
                        throw failure("HTTP_" + response.getStatusCode().value());
                    })
                    .body(String.class);
        } catch (RestClientException exception) {
            for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
                if (cause instanceof HttpTimeoutException) {
                    throw failure("TIMEOUT");
                }
            }
            // Closing an overdue response body may surface as an ordinary I/O error.
            if (Duration.ofNanos(System.nanoTime() - started).compareTo(limit) >= 0) {
                throw failure("TIMEOUT");
            }
            throw failure("UNAVAILABLE");
        }
        try {
            if (body == null) {
                throw failure("INVALID_RESPONSE");
            }
            return json.readTree(body);
        } catch (JacksonException exception) {
            throw failure("INVALID_RESPONSE");
        }
    }

    private Failure failure(String reason) {
        return new Failure(stage + "_" + reason);
    }

    static final class Failure extends RuntimeException {
        Failure(String code) {
            super(code);
        }
    }
}
