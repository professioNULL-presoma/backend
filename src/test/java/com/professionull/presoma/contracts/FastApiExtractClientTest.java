package com.professionull.presoma.contracts;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FastApiExtractClientTest {
    private static final String PAGES = """
            [{"page":1,"text":"Monthly rent: 450000 KRW","width":800,"height":1000,
            "lines":[{"text":"Monthly rent: 450000 KRW","confidence":0.9,"bbox":[1,2,200,20]}]}]
            """;
    private static final String RESULT = """
            {"lease_type":"MONTHLY_RENT","contract_kind":null,"property_type":"ONE_ROOM",
            "property_address_masked":null,"deposit_amount":null,"deposit_schedule":[],
            "monthly_rent_amount":450000,"rent_payment_day":null,"maintenance_fee_amount":null,
            "maintenance_fee_details":null,"contract_signed_date":null,"handover_date":null,
            "lease_start_date":"2027-01-01","lease_end_date":null,"special_terms":[],
            "evidence":[{"field":"monthly_rent_amount","page":1,"clause_label":null,
            "text":"Monthly rent: 450000 KRW","bbox":[0.01,0.02,0.2,0.3]}],
            "meta":{"model_name":"fixture","model_version":"fixture-v1","prompt_version":2,"extraction_version":2}}
            """;

    private final AtomicInteger calls = new AtomicInteger();
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private HttpServer server;
    private FastApiExtractClient client;

    @BeforeEach
    void open() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new FastApiExtractClient("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofSeconds(2), Duration.ofSeconds(2), json);
    }

    @AfterEach
    void close() {
        server.stop(0);
    }

    @Test
    void sendsStoredPagesAsJsonAndKeepsEvidenceAndNulls() {
        respond(200, RESULT);

        var result = client.extract(PAGES, Instant.MAX);

        assertThat(contentType.get()).startsWith("application/json");
        assertThat(json.readTree(body.get())).isEqualTo(json.createObjectNode().set("pages", json.readTree(PAGES)));
        assertThat(result.path("monthly_rent_amount").longValue()).isEqualTo(450_000);
        assertThat(result.path("deposit_amount").isNull()).isTrue();
        assertThat(result.path("evidence").get(0).path("bbox").size()).isEqualTo(4);
    }

    @Test
    void rejectsAnInvalidExtractedDate() {
        respond(200, RESULT.replace("2027-01-01", "2027-02-30"));
        assertThatThrownBy(() -> client.extract(PAGES, Instant.MAX))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("EXTRACT_INVALID_RESPONSE");
    }

    @Test
    void reportsTheExtractStageErrorWithoutTheUpstreamBody() {
        respond(504, "{\"detail\":\"provider timeout\"}");
        assertThatThrownBy(() -> client.extract(PAGES, Instant.MAX))
                .isInstanceOf(FastApiClient.Failure.class).hasMessage("EXTRACT_HTTP_504");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void retriesBadGatewayOnceWithTheSameRequest() {
        respond(502, 200, RESULT);
        assertThat(client.extract(PAGES, Instant.MAX).path("monthly_rent_amount").longValue()).isEqualTo(450000);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void doesNotRetryInvalidInputOrStartAfterTheDeadline() {
        respond(422, "{}");
        assertThatThrownBy(() -> client.extract(PAGES, Instant.EPOCH)).hasMessage("EXTRACT_TIMEOUT");
        assertThat(calls.get()).isZero();
        assertThatThrownBy(() -> client.extract(PAGES, Instant.MAX)).hasMessage("EXTRACT_HTTP_422");
        assertThat(calls.get()).isOne();
    }

    private void respond(int status, String response) {
        respond(status, status, response);
    }

    private void respond(int firstStatus, int laterStatus, String response) {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        server.createContext("/extract", exchange -> {
            try (exchange) {
                contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(calls.incrementAndGet() == 1 ? firstStatus : laterStatus, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }
}
