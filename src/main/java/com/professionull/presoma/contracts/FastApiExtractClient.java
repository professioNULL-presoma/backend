package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.FastApiClient.Failure;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class FastApiExtractClient {
    private final FastApiClient http;
    private final ObjectMapper json;

    FastApiExtractClient(String baseUrl, Duration connectTimeout, Duration readTimeout, ObjectMapper json) {
        this.http = new FastApiClient(baseUrl, "/extract", "EXTRACT", connectTimeout, readTimeout, json);
        this.json = json;
    }

    JsonNode extract(String storedPages, Instant deadline) {
        var pages = json.readTree(storedPages);
        if (!pages.isArray() || pages.isEmpty()) {
            throw new Failure("EXTRACT_INVALID_PAGES");
        }
        var result = http.postWithRetry(MediaType.APPLICATION_JSON, Map.of("pages", pages), deadline);
        validate(result);
        return result;
    }

    private static void validate(JsonNode result) {
        var version = result.path("meta").path("extraction_version");
        var rentDay = result.path("rent_payment_day");
        var maintenance = result.path("maintenance_fee_details");
        if (!version.isInt() || version.intValue() < 1 || !(maintenance.isNull() || maintenance.isObject())
                || !(rentDay.isNull() || (rentDay.isInt() && rentDay.intValue() >= 1 && rentDay.intValue() <= 31))) {
            throw new Failure("EXTRACT_INVALID_RESPONSE");
        }
        for (String name : List.of("lease_type", "contract_kind", "property_type", "property_address_masked")) {
            var field = result.path(name);
            if (!field.isNull() && !field.isString()) {
                throw new Failure("EXTRACT_INVALID_RESPONSE");
            }
        }
        for (String name : List.of("deposit_amount", "monthly_rent_amount", "maintenance_fee_amount")) {
            var field = result.path(name);
            if (!field.isNull() && !(field.isIntegralNumber() && field.canConvertToLong())) {
                throw new Failure("EXTRACT_INVALID_RESPONSE");
            }
        }
        for (String name : List.of("deposit_schedule", "special_terms", "evidence")) {
            if (!result.path(name).isArray()) {
                throw new Failure("EXTRACT_INVALID_RESPONSE");
            }
        }
        for (String name : List.of("contract_signed_date", "handover_date", "lease_start_date", "lease_end_date")) {
            var field = result.path(name);
            if (field.isNull()) {
                continue;
            }
            if (!field.isString()) {
                throw new Failure("EXTRACT_INVALID_RESPONSE");
            }
            try {
                LocalDate.parse(field.stringValue());
            } catch (DateTimeParseException exception) {
                throw new Failure("EXTRACT_INVALID_RESPONSE");
            }
        }
    }
}
