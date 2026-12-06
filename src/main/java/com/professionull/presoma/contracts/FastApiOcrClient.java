package com.professionull.presoma.contracts;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class FastApiOcrClient {
    private final RestClient http;
    private final URI endpoint;
    private final ObjectMapper json;

    FastApiOcrClient(String baseUrl, Duration connectTimeout, Duration readTimeout, ObjectMapper json) {
        URI base = URI.create(baseUrl);
        if ((!"http".equals(base.getScheme()) && !"https".equals(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("OCR_BASE_URL must be an HTTP(S) base URL");
        }
        if (connectTimeout.toMillis() <= 0 || readTimeout.toMillis() <= 0) {
            throw new IllegalArgumentException("OCR timeouts must be at least one millisecond");
        }
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(connectTimeout);
        requests.setReadTimeout(readTimeout);
        this.http = RestClient.builder().requestFactory(requests).build();
        this.endpoint = URI.create(baseUrl.replaceFirst("/+$", "") + "/ocr");
        this.json = json;
    }

    Result readWithRetry(String objectKey) {
        try {
            return read(objectKey);
        } catch (Failure failure) {
            if (!"OCR_HTTP_502".equals(failure.getMessage()) && !"OCR_HTTP_504".equals(failure.getMessage())) {
                throw failure;
            }
            return read(objectKey);
        }
    }

    Result read(String objectKey) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("s3_key", objectKey);
        String body;
        try {
            body = http.post().uri(endpoint)
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(form)
                    .retrieve()
                    .onStatus(status -> status.value() != 200, (request, response) -> {
                        throw new Failure("OCR_HTTP_" + response.getStatusCode().value());
                    })
                    .body(String.class);
        } catch (RestClientException exception) {
            for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
                if (cause instanceof SocketTimeoutException) {
                    throw new Failure("OCR_TIMEOUT");
                }
            }
            throw new Failure("OCR_UNAVAILABLE");
        }
        try {
            if (body == null) {
                throw new Failure("OCR_INVALID_RESPONSE");
            }
            return parse(json.readTree(body));
        } catch (JacksonException exception) {
            throw new Failure("OCR_INVALID_RESPONSE");
        }
    }

    private static Result parse(JsonNode response) {
        JsonNode count = response.path("page_count");
        JsonNode pages = response.path("pages");
        JsonNode retakePages = response.path("retake_pages");
        if (!count.isInt() || count.intValue() < 1 || !pages.isArray() || count.intValue() != pages.size()
                || !retakePages.isArray()) {
            throw new Failure("OCR_INVALID_RESPONSE");
        }
        var expectedRetakePages = new ArrayList<Integer>();
        for (int index = 0; index < pages.size(); index++) {
            JsonNode page = pages.get(index);
            if (!page.path("page").isInt() || page.path("page").intValue() != index + 1
                    || !positiveInt(page.path("width")) || !positiveInt(page.path("height"))
                    || !page.path("text").isString() || !page.path("lines").isArray()
                    || !confidence(page.path("avg_confidence")) || !page.path("needs_retake").isBoolean()) {
                throw new Failure("OCR_INVALID_RESPONSE");
            }
            for (JsonNode line : page.path("lines")) {
                JsonNode bbox = line.path("bbox");
                if (!line.path("text").isString() || !confidence(line.path("confidence"))
                        || !bbox.isArray() || bbox.size() != 4) {
                    throw new Failure("OCR_INVALID_RESPONSE");
                }
                for (JsonNode coordinate : bbox) {
                    if (!coordinate.isNumber() || !Double.isFinite(coordinate.doubleValue())) {
                        throw new Failure("OCR_INVALID_RESPONSE");
                    }
                }
            }
            if (page.path("needs_retake").booleanValue()) {
                expectedRetakePages.add(index + 1);
            }
        }
        if (retakePages.size() != expectedRetakePages.size()) {
            throw new Failure("OCR_INVALID_RESPONSE");
        }
        for (int index = 0; index < retakePages.size(); index++) {
            JsonNode page = retakePages.get(index);
            if (!page.isInt() || page.intValue() != expectedRetakePages.get(index)) {
                throw new Failure("OCR_INVALID_RESPONSE");
            }
        }
        return new Result(pages, retakePages);
    }

    private static boolean positiveInt(JsonNode node) {
        return node.isInt() && node.intValue() > 0;
    }

    private static boolean confidence(JsonNode node) {
        return node.isNumber() && node.doubleValue() >= 0 && node.doubleValue() <= 1;
    }

    record Result(JsonNode pages, JsonNode retakePages) {}

    static final class Failure extends RuntimeException {
        Failure(String code) {
            super(code);
        }
    }
}
