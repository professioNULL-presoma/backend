package com.professionull.presoma.api;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Envelope<Void>> domainError(ApiException ex) {
        return ResponseEntity.status(ex.status()).contentType(MediaType.APPLICATION_JSON)
                .body(Envelope.failure(ex.code(), ex.getMessage(), ex.details()));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Envelope<Void>> databaseError(DataAccessException ex) {
        log.error("Database operation failed ({})", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON)
                .body(Envelope.failure("SERVICE_UNAVAILABLE", "잠시 후 다시 시도해 주세요.", List.of()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Envelope<Void>> unexpectedError(Exception ex) {
        log.error("Unhandled API exception", ex);
        return ResponseEntity.internalServerError().contentType(MediaType.APPLICATION_JSON)
                .body(Envelope.failure("INTERNAL_ERROR", "요청을 처리할 수 없어요.", List.of()));
    }

    @Override
    protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        Envelope<Void> error = switch (status.value()) {
            case 400 -> Envelope.failure("INVALID_REQUEST", "요청 값을 확인해 주세요.", List.of());
            case 404 -> Envelope.failure("NOT_FOUND", "요청한 경로를 찾을 수 없어요.", List.of());
            case 405 -> Envelope.failure("METHOD_NOT_ALLOWED", "요청 방식을 확인해 주세요.", List.of());
            case 406 -> Envelope.failure("NOT_ACCEPTABLE", "응답 형식을 확인해 주세요.", List.of());
            case 413 -> Envelope.failure("FILE_TOO_LARGE", "요청 크기를 확인해 주세요.", List.of());
            case 415 -> Envelope.failure("UNSUPPORTED_MEDIA_TYPE", "요청 본문의 형식을 확인해 주세요.", List.of());
            default -> Envelope.failure("REQUEST_FAILED", "요청을 처리할 수 없어요.", List.of());
        };
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_JSON).body(error);
    }
}
