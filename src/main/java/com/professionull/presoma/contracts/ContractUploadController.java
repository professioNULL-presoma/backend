package com.professionull.presoma.contracts;

import com.professionull.presoma.api.Envelope;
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

    @PostMapping("/contracts/{contractId}/analyses")
    public ResponseEntity<Registration> retake(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("contractId") UUID contractId,
            @RequestBody RetakeRequest request) {
        Registration receipt = uploads.retake(memberId(authorization), contractId, request).registration();
        return ResponseEntity.accepted().body(receipt);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<?> invalidContractId() {
        return error(UploadException.invalid("contractId", "계약서 ID를 확인해 주세요."));
    }

    @PostMapping(value = "/uploads", params = "purpose")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadGrant issueForPurpose(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                       @org.springframework.web.bind.annotation.RequestParam("purpose") String purpose,
                                       @RequestBody UploadRequest request) {
        UUID user = memberId(authorization);
        if (!"registry".equals(purpose)) {
            throw UploadException.invalid("purpose", "등기부는 registry, 계약서는 purpose 생략으로 요청해 주세요.");
        }
        return uploads.issueRegistry(user, request);
    }

    @PostMapping(value = "/uploads", params = "!purpose")
    @ResponseStatus(HttpStatus.CREATED)
    public UploadGrant issue(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                             @RequestBody UploadRequest request) {
        return uploads.issue(memberId(authorization), request);
    }

    @PostMapping("/contracts")
    public ResponseEntity<Registration> register(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody RegisterRequest request) {
        Receipt receipt = uploads.register(memberId(authorization), request);
        Registration body = receipt.registration();
        if (receipt.replayed()) {
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.created(URI.create("/api/v1/contracts/" + body.contractId())).body(body);
    }

    private UUID memberId(String authorization) {
        return auth.currentMember(authorization).id();
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Envelope<Void>> dataError() {
        return error(UploadException.unavailable());
    }

    private ResponseEntity<Envelope<Void>> error(UploadException error) {
        return ResponseEntity.status(error.status()).body(Envelope.failure(error.code(), error.getMessage(), error.details()));
    }

    public record UploadRequest(String displayName, String fileType, Long fileSizeBytes,
                                UUID consentDocumentId, Boolean agreed, String checksumSha256) {}
    public record UploadGrant(UUID uploadId, String uploadUrl, String objectUrl, Map<String, String> fields,
                              long expiresIn) {}
    public record RegisterRequest(String title, List<UploadedFile> files, List<UUID> consentDocumentIds) {}
    public record RetakeRequest(UUID previousAttemptId, List<UploadedFile> files, List<UUID> consentDocumentIds) {}
    public record UploadedFile(UUID uploadId, String objectUrl, Integer uploadOrder) {}
    public record Registration(UUID contractId, UUID analysisAttemptId, String analysisStatus, boolean hasResult) {}
    record Receipt(Registration registration, boolean replayed) {}
}
