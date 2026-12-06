package com.professionull.presoma.contracts;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class FastApiClient {
    private final RestClient http;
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
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(connectTimeout);
        requests.setReadTimeout(readTimeout);
        this.http = RestClient.builder().requestFactory(requests).build();
        this.endpoint = URI.create(baseUrl.replaceFirst("/+$", "") + path);
        this.json = json;
        this.stage = stage;
    }

    JsonNode post(MediaType contentType, Object requestBody) {
        String body;
        try {
            body = http.post().uri(endpoint)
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
                if (cause instanceof SocketTimeoutException) {
                    throw failure("TIMEOUT");
                }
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
