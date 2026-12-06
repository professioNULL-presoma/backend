package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.FastApiClient.Failure;
import java.time.Duration;
import java.util.ArrayList;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class FastApiOcrClient {
    private final FastApiClient http;

    FastApiOcrClient(String baseUrl, Duration connectTimeout, Duration readTimeout, ObjectMapper json) {
        this.http = new FastApiClient(baseUrl, "/ocr", "OCR", connectTimeout, readTimeout, json);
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
        return parse(http.post(MediaType.MULTIPART_FORM_DATA, form));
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

}
