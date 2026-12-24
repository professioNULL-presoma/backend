package com.professionull.presoma.contracts;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FastApiOcrClientTest {
    private static final String RESULT = """
            {"page_count":1,"pages":[{"page":1,"width":800,"height":1000,"text":"Fictional lease",
            "lines":[{"text":"Fictional lease","confidence":0.9,"bbox":[1,2,200,20]}],
            "avg_confidence":0.9,"needs_retake":true}],"retake_pages":[1]}
            """;

    private HttpServer server;
    private FastApiOcrClient client;

    @BeforeEach
    void open() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new FastApiOcrClient("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofSeconds(1), Duration.ofMillis(600), new ObjectMapper());
    }

    @AfterEach
    void close() {
        server.stop(0);
    }

    @Test
    void sendsOnlyTheObjectKeyAsMultipartAndPreservesPageMetadata() {
        var contentType = new AtomicReference<String>();
        var requestBody = new AtomicReference<String>();
        server.createContext("/ocr", exchange -> {
            try (exchange) {
                contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, RESULT.getBytes(StandardCharsets.UTF_8).length);
                exchange.getResponseBody().write(RESULT.getBytes(StandardCharsets.UTF_8));
            }
        });

        var result = client.read("incoming/fixture");

        assertThat(contentType.get()).startsWith("multipart/form-data;");
        assertThat(requestBody.get()).contains("name=\"s3_key\"", "\r\n\r\nincoming/fixture\r\n")
                .doesNotContain("filename=", "name=\"files\"");
        assertThat(result.retakePages().get(0).intValue()).isEqualTo(1);
        assertThat(result.pages().get(0).path("lines").get(0).path("bbox").size()).isEqualTo(4);
    }

    @Test
    void rejectsAnInconsistentRetakeResponse() {
        respond(200, RESULT.replace("[1]}", "[]}"));
        assertThatThrownBy(() -> client.read("incoming/fixture"))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("OCR_INVALID_RESPONSE");
    }

    @Test
    void recordsUpstreamStatusWithoutIncludingItsBody() {
        respond(502, "{\"detail\":\"internal storage error\"}");
        assertThatThrownBy(() -> client.read("incoming/fixture"))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("OCR_HTTP_502");
    }

    @Test
    void retriesOneTemporaryGatewayFailure() {
        var calls = new AtomicInteger();
        server.createContext("/ocr", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                if (calls.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(502, -1);
                } else {
                    byte[] body = RESULT.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            }
        });
        assertThat(client.readWithRetry("incoming/fixture", Instant.MAX).pages().size()).isEqualTo(1);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void stopsAfterASecondGatewayTimeout() {
        var calls = new AtomicInteger();
        server.createContext("/ocr", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                exchange.sendResponseHeaders(504, -1);
            }
        });
        assertThatThrownBy(() -> client.readWithRetry("incoming/fixture", Instant.MAX))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("OCR_HTTP_504");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void doesNotRetryInvalidInput() {
        var calls = new AtomicInteger();
        server.createContext("/ocr", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                exchange.sendResponseHeaders(400, -1);
            }
        });
        assertThatThrownBy(() -> client.readWithRetry("incoming/fixture", Instant.MAX))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("OCR_HTTP_400");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void timesOutWhenTheResponseBodyStopsArriving() {
        server.createContext("/ocr", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 20);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        assertThatThrownBy(() -> client.read("incoming/fixture"))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("OCR_TIMEOUT");
    }

    private void respond(int status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        server.createContext("/ocr", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }
}
