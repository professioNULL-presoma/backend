package com.professionull.presoma.api;

import java.util.List;

public record Envelope<T>(boolean success, T data, ErrorBody error) {
    public static <T> Envelope<T> ok(T data) {
        return new Envelope<>(true, data, null);
    }

    public static <T> Envelope<T> failure(String code, String message, List<Detail> details) {
        return new Envelope<>(false, null, new ErrorBody(code, message, details));
    }

    public record ErrorBody(String code, String message, List<Detail> details) {}
    public record Detail(String field, String reason) {}
}
