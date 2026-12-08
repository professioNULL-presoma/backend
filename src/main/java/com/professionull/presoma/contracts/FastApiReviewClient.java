package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.FastApiClient.Failure;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class FastApiReviewClient {
    private final FastApiClient http;
    private final ObjectMapper json;

    FastApiReviewClient(String baseUrl, Duration connectTimeout, Duration readTimeout, ObjectMapper json) {
        this.http = new FastApiClient(baseUrl, "/review", "REVIEW", connectTimeout, readTimeout, json);
        this.json = json;
    }

    JsonNode review(String pages, JsonNode contract, Instant deadline) {
        var body = Map.of("pages", json.readTree(pages), "contract", contract);
        JsonNode result = http.postWithRetry(MediaType.APPLICATION_JSON, body, deadline);
        validate(result);
        return result;
    }

    private static void validate(JsonNode result) {
        var meta = result.path("meta");
        var findings = result.path("findings");
        if (!hasText(result.path("summary")) || !findings.isArray()
                || !hasText(meta.path("model_name")) || !hasText(meta.path("model_version"))
                || !meta.path("prompt_version").isInt()) {
            throw new Failure("REVIEW_INVALID_RESPONSE");
        }
        var ids = new HashSet<String>();
        for (var finding : findings) {
            var id = finding.path("id");
            var question = finding.path("question");
            boolean validQuestion = switch (finding.path("risk_level").asString("")) {
                case "GOOD" -> question.isNull();
                case "CAUTION", "CHECK" -> hasText(question);
                default -> false;
            };
            if (!validQuestion || !hasText(id) || !ids.add(id.stringValue())
                    || !hasText(finding.path("topic")) || !hasText(finding.path("title"))
                    || !hasText(finding.path("category")) || !hasText(finding.path("explanation"))
                    || !finding.path("evidence").isArray() || !finding.path("actions").isArray()
                    || !finding.path("law_refs").isArray()) {
                throw new Failure("REVIEW_INVALID_RESPONSE");
            }
        }
    }

    private static boolean hasText(JsonNode node) {
        return node.isString() && !node.stringValue().isBlank();
    }
}
