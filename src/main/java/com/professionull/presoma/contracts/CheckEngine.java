package com.professionull.presoma.contracts;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("postgres")
class CheckEngine {
    private static final Set<String> REGISTRY = Set.of("prior_mortgage", "title_restriction", "recent_transfer");
    private static final Set<String> INFO = Set.of("priority_repayment", "balance_day_registry");
    private static final Set<String> SCORED = Set.of("jeonse_ratio", "guarantee_insurance", "senior_debt_ratio",
            "prior_mortgage", "title_restriction", "recent_transfer", "illegal_building", "contract_party",
            "deposit_account", "tax_arrears", "landlord_hug_list");
    private final FastApiClient client;

    CheckEngine(@Value("${CHECK_BASE_URL:${OCR_BASE_URL:}}") String url, ObjectMapper json) {
        client = url.isBlank() ? null : new FastApiClient(url, "/check", "CHECK",
                Duration.ofSeconds(5), Duration.ofSeconds(90), json);
    }

    void requireConfigured() {
        if (client == null) throw UploadException.unavailable();
    }

    JsonNode run(Map<String, Object> input) {
        requireConfigured();
        return validate(client.post(MediaType.APPLICATION_JSON, input, Instant.now().plusSeconds(90)));
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("CHECK_INVALID_RESPONSE");
    }

    static JsonNode validate(JsonNode data) {
        require(data != null && data.isObject() && data.path("items").isArray() && !data.path("items").isEmpty());
        boolean registryChecked = false;
        var seen = new HashSet<String>();
        int checked = 0, passed = 0, missing = SCORED.size();
        for (var item : data.path("items")) {
            String id = item.path("id").asString("");
            require((INFO.contains(id) || SCORED.contains(id)) && item.path("id").isString() && !id.isBlank() && seen.add(id));
            var flag = item.path("passed");
            String status = item.path("status").asString("");
            require(Set.of("checked", "missing", "unreadable").contains(status));
            if (INFO.contains(id)) {
                require(flag.isNull());
            } else if ("checked".equals(status)) {
                require(flag.isBoolean());
                registryChecked |= REGISTRY.contains(id);
                checked++;
                missing--;
                if (flag.asBoolean()) passed++;
            } else {
                require(flag.isNull());

            }
        }
        var grade = data.path("grade");
        require(registryChecked ? Set.of("확인 양호", "주의", "확인 필요").contains(grade.asString(""))
                : grade.isNull());
        var viewed = data.get("registry_viewed_on");
        if (viewed != null && !viewed.isNull()) {
            require(viewed.isString());
            java.time.LocalDate.parse(viewed.asString());
        }
        JsonNode score = data.path("score");
        require(count(score, "checked", checked) && count(score, "passed", passed) && count(score, "missing", missing));
        // Do not persist the engine's address echo or request metadata.
        var result = data.deepCopy();
        ((tools.jackson.databind.node.ObjectNode) result).retain("items", "grade", "score", "notice", "disclaimer", "engine_version", "registry_viewed_on");
        return result;
    }

    private static boolean count(JsonNode score, String key, int expected) {
        return score.path(key).isIntegralNumber() && score.path(key).asLong() == expected;
    }
}
