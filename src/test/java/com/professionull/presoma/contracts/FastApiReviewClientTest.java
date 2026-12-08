package com.professionull.presoma.contracts;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FastApiReviewClientTest {
    private static final String FINDING = """
            {"id":"f1","category":"MISSING","risk_level":"CHECK","topic":"REPAIR","title":"Repairs",
             "explanation":"No clause","actions":[],"evidence":[],"question":"Who pays?","law_refs":[]}
            """;
    private static final String RESPONSE = """
            {"summary":"One item","counts":{"CAUTION":0,"CHECK":1,"GOOD":0},"findings":[%s],
             "meta":{"model_name":"fixture","model_version":"v1","prompt_version":4}}
            """;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger calls = new AtomicInteger();
    private final ConcurrentLinkedQueue<String> bodies = new ConcurrentLinkedQueue<>();
    private FastApiReviewClient client;
    private HttpServer server;

    @BeforeEach
    void open() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new FastApiReviewClient("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofSeconds(2), Duration.ofSeconds(2), json);
    }

    @AfterEach
    void close() {
        server.stop(0);
    }

    @Test
    void resendsTheSamePagesAndFullExtractionAfterBadGateway() {
        respond(502, 200, RESPONSE.formatted(FINDING));
        var pages = json.readTree("[{\"page\":1,\"text\":\"sample\",\"lines\":[]}]");
        var extraction = json.readTree("{\"monthly_rent_amount\":450000,\"evidence\":[],\"meta\":{\"extraction_version\":2}}");
        var response = client.review(pages.toString(), extraction, Instant.MAX);

        assertThat(calls.get()).isEqualTo(2);
        assertThat(bodies).hasSize(2).containsOnly(bodies.element());
        var request = json.readTree(bodies.element());
        assertThat(request.path("pages")).isEqualTo(pages);
        assertThat(request.path("contract")).isEqualTo(extraction);
        assertThat(response.path("findings").get(0).path("id").stringValue()).isEqualTo("f1");
    }

    @Test
    void rejectsMissingQuestionBeforePublishingFinding() {
        respond(200, 200, RESPONSE.formatted(FINDING.replace("\"Who pays?\"", "null")));
        assertThatThrownBy(() -> client.review("[]", json.createObjectNode(), Instant.MAX)).hasMessage("REVIEW_INVALID_RESPONSE");
        assertThat(calls.get()).isOne();
    }

    @Test
    void rejectsDuplicateFindingIds() {
        respond(200, 200, RESPONSE.formatted(FINDING + "," + FINDING));
        assertThatThrownBy(() -> client.review("[]", json.createObjectNode(), Instant.MAX)).hasMessage("REVIEW_INVALID_RESPONSE");
    }

    @Test
    void stopsWaitingForReviewAtTheRemainingAttemptDeadline() {
        var release = new CountDownLatch(1);
        server.createContext("/review", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        var started = Instant.now();
        try {
            assertThatThrownBy(() -> client.review("[]", json.createObjectNode(), started.plusMillis(500)))
                    .hasMessage("REVIEW_TIMEOUT");
            assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofMillis(1800));
            assertThat(calls.get()).isOne();
        } finally {
            release.countDown();
        }
    }

    private void respond(int firstStatus, int laterStatus, String response) {
        server.createContext("/review", exchange -> {
            try (exchange) {
                bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                int status = calls.incrementAndGet() == 1 ? firstStatus : laterStatus;
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }
}
