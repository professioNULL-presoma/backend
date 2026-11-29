package com.professionull.presoma.contracts;

import java.util.List;
import org.springframework.http.HttpStatus;

final class UploadException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final List<Detail> details;

    UploadException(HttpStatus status, String code, String message) {
        this(status, code, message, List.of());
    }

    private UploadException(HttpStatus status, String code, String message, List<Detail> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    static UploadException invalid(String field, String message) {
        return new UploadException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message,
                List.of(new Detail(field, message)));
    }

    static UploadException conflict(String code, String message) {
        return new UploadException(HttpStatus.CONFLICT, code, message);
    }

    static UploadException consentRequired() {
        return new UploadException(HttpStatus.BAD_REQUEST, "CONSENT_REQUIRED", "계약서 처리 동의를 확인해 주세요.");
    }

    static UploadException invalidConsent() {
        return new UploadException(HttpStatus.BAD_REQUEST, "INVALID_CONSENT", "필수 계약 처리 동의를 확인해 주세요.");
    }

    static UploadException changedConsent() {
        return conflict("CONSENT_VERSION_CHANGED", "현재 계약 동의 문서를 다시 확인해 주세요.");
    }

    static UploadException tooLarge() {
        return new UploadException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE", "파일은 20 MB까지 올릴 수 있어요.");
    }

    static UploadException unsupportedType() {
        return new UploadException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE",
                "JPEG, PNG, PDF 파일을 올려 주세요.");
    }

    static UploadException notReady() {
        return conflict("UPLOAD_NOT_READY", "업로드한 파일을 찾을 수 없어요.");
    }

    static UploadException invalidFile(String code, String message) {
        return new UploadException(HttpStatus.UNPROCESSABLE_CONTENT, code, message);
    }

    static UploadException unavailable() {
        return new UploadException(HttpStatus.SERVICE_UNAVAILABLE, "ANALYSIS_UNAVAILABLE",
                "지금은 계약서를 접수할 수 없어요. 잠시 후 다시 시도해 주세요.");
    }

    HttpStatus status() { return status; }
    String code() { return code; }
    List<Detail> details() { return details; }

    record Detail(String field, String reason) {}
}
