package com.professionull.presoma.contracts;

import com.professionull.presoma.auth.AuthException;
import com.professionull.presoma.auth.AuthService;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1")
public class ContractUploadController {
    private final AuthService auth;
    private final ContractUploadService uploads;

    ContractUploadController(AuthService auth, ContractUploadService uploads) {
        this.auth = auth;
        this.uploads = uploads;
    }

    @PostMapping("/uploads")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadGrant issue(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                             @RequestBody UploadRequest request) {
        return uploads.issue(memberId(authorization), request);
    }

    @PostMapping("/contracts")
    public ResponseEntity<Registration> register(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody RegisterRequest request) {
        return registrationResponse(uploads.register(memberId(authorization), request));
    }

    @PostMapping("/contracts/{contractId}/analyses")
    public ResponseEntity<Registration> retake(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("contractId") UUID contractId,
            @RequestBody RetakeRequest request) {
        Registration receipt = uploads.retake(memberId(authorization), contractId, request).registration();
        return ResponseEntity.accepted().body(receipt);
    }

    private ResponseEntity<Registration> registrationResponse(Receipt receipt) {
        Registration body = receipt.registration();
        if (receipt.replayed()) {
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.created(URI.create("/api/v1/contracts/" + body.contractId())).body(body);
    }

    private UUID memberId(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            throw new UploadException(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "로그인해 주세요.");
        }
        return auth.currentMember(authorization).id();
    }

    @ExceptionHandler(AuthException.class)
    ResponseEntity<ErrorBody> authError(AuthException error) {
        if (error.status() == HttpStatus.UNAUTHORIZED) {
            String code = error.isTokenExpired() ? "TOKEN_EXPIRED" : "INVALID_TOKEN";
            return error(new UploadException(error.status(), code, error.getMessage()));
        }
        return error(UploadException.unavailable());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, HttpMediaTypeNotSupportedException.class})
    ResponseEntity<ErrorBody> unreadableBody() {
        return error(UploadException.invalid("body", "요청 본문을 확인해 주세요."));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorBody> invalidContractId() {
        return error(UploadException.invalid("contractId", "계약서 ID를 확인해 주세요."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ErrorBody> dataError() {
        return error(UploadException.unavailable());
    }

    @ExceptionHandler(UploadException.class)
    ResponseEntity<ErrorBody> error(UploadException error) {
        return ResponseEntity.status(error.status())
                .body(new ErrorBody(error.code(), error.getMessage(), error.details()));
    }

    public record UploadRequest(String displayName, String fileType, Long fileSizeBytes,
                                UUID consentDocumentId, Boolean agreed) {}
    public record UploadGrant(UUID uploadId, String uploadUrl, String objectUrl, Map<String, String> headers,
                              long expiresIn) {}
    public record RegisterRequest(String title, List<UploadedFile> files, List<UUID> consentDocumentIds) {}
    public record RetakeRequest(UUID previousAttemptId, List<UploadedFile> files, List<UUID> consentDocumentIds) {}
    public record UploadedFile(UUID uploadId, String objectUrl, Integer uploadOrder) {}
    public record Registration(UUID contractId, UUID analysisAttemptId, String analysisStatus, boolean hasResult) {}
    record Receipt(Registration registration, boolean replayed) {}
    public record ErrorBody(String code, String message, List<UploadException.Detail> details) {}
}
