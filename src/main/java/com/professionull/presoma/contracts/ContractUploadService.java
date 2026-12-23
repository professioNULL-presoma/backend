package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.ContractUploadController.Receipt;
import com.professionull.presoma.contracts.ContractUploadController.RegisterRequest;
import com.professionull.presoma.contracts.ContractUploadController.Registration;
import com.professionull.presoma.contracts.ContractUploadController.RetakeRequest;
import com.professionull.presoma.contracts.ContractUploadController.UploadGrant;
import com.professionull.presoma.contracts.ContractUploadController.UploadRequest;
import com.professionull.presoma.contracts.ContractUploadController.UploadedFile;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
class ContractUploadService {
    static final int MAX_FILE_BYTES = 20_000_000;
    static final String PDF = "application/pdf";
    static final String JPEG = "image/jpeg";
    static final String PNG = "image/png";
    private static final Set<String> IN_PROGRESS = Set.of("UPLOADED", "OCR_PROCESSING", "EXTRACTING", "REVIEWING");
    private static final String CONTRACT_PROCESSING = "CONTRACT_PROCESSING";
    private static final Map<String, Set<String>> EXTENSIONS = Map.of(
            PDF, Set.of("pdf"), JPEG, Set.of("jpg", "jpeg"), PNG, Set.of("png"));

    private final JdbcClient db;
    private final UploadStorage storage;
    private final ApplicationEventPublisher events;

    ContractUploadService(JdbcClient db, UploadStorage storage, ApplicationEventPublisher events) {
        this.db = db;
        this.storage = storage;
        this.events = events;
    }

    @Transactional
    public UploadGrant issue(UUID userId, UploadRequest request) {
        return issue(userId, request, false);
    }

    @Transactional
    public UploadGrant issueRegistry(UUID userId, UploadRequest request) {
        if (!PDF.equals(request.fileType())) {
            throw UploadException.invalid("fileType", "등기부는 마스킹된 PDF만 올릴 수 있어요.");
        }
        return issue(userId, request, true);
    }

    private UploadGrant issue(UUID userId, UploadRequest request, boolean registry) {
        String name = request.displayName() == null ? "" : request.displayName().strip();
        if (name.isEmpty() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)) {
            throw UploadException.invalid("displayName", "파일명을 확인해 주세요.");
        }
        if (request.fileSizeBytes() == null || request.fileSizeBytes() <= 0) {
            throw UploadException.invalid("fileSizeBytes", "파일 크기를 확인해 주세요.");
        }
        if (request.fileSizeBytes() > MAX_FILE_BYTES) {
            throw UploadException.tooLarge();
        }
        int dot = name.lastIndexOf('.');
        if (request.fileType() == null || dot < 1 || !EXTENSIONS.getOrDefault(request.fileType(), Set.of())
                .contains(name.substring(dot + 1).toLowerCase(Locale.ROOT))) {
            throw UploadException.unsupportedType();
        }
        if (!Boolean.TRUE.equals(request.agreed())) {
            throw UploadException.consentRequired();
        }
        if (request.consentDocumentId() == null) {
            throw UploadException.invalidConsent();
        }
        validateConsent(Set.of(request.consentDocumentId()));

        UUID id = UUID.randomUUID();
        UploadStorage.SignedGrant signed = storage.sign(id, request.fileType(), request.fileSizeBytes(), request.checksumSha256(), registry);
        db.sql("""
                INSERT INTO uploads (id, user_id, consent_document_id, agreed_at, object_key, display_name,
                                     file_type, file_size_bytes, expires_at, storage_bucket, object_url)
                VALUES (:id, :userId, :consentId, CURRENT_TIMESTAMP, :key, :name, :fileType, :fileSize,
                        :expiresAt, :bucket, :objectUrl)
                """)
                .param("id", id).param("userId", userId).param("consentId", request.consentDocumentId())
                .param("key", signed.objectKey()).param("name", name).param("fileType", request.fileType())
                .param("fileSize", request.fileSizeBytes()).param("expiresAt", signed.expiresAt())
                .param("bucket", signed.bucket()).param("objectUrl", signed.objectUrl()).update();
        return new UploadGrant(id, signed.uploadUrl(), signed.objectUrl(), signed.fields(),
                UploadStorage.GRANT_DURATION.toSeconds());
    }

    @Transactional
    public Receipt register(UUID userId, RegisterRequest request) {
        String title = request.title() == null ? "" : request.title().strip();
        if (title.length() > 255 || title.chars().anyMatch(Character::isISOControl)) {
            throw UploadException.invalid("title", "계약서 제목을 확인해 주세요.");
        }
        return registerAttempt(userId, title, null, null, request.files(), request.consentDocumentIds());
    }

    @Transactional
    public Receipt retake(UUID userId, UUID contractId, RetakeRequest request) {
        if (request.previousAttemptId() == null) {
            throw UploadException.invalid("previousAttemptId", "이전 분석 시도 ID를 확인해 주세요.");
        }
        // Serialize retakes for the same contract, including requests with different upload IDs.
        RetakeTarget target = db.sql("""
                SELECT c.id, c.processing_status, r.id IS NOT NULL AS has_result
                """ + PublishedResult.FROM_CONTRACT + """
                WHERE c.id = :contractId AND c.user_id = :userId
                  AND c.deleted_at IS NULL AND c.status IN ('ACTIVE', 'PRIVATE')
                FOR UPDATE OF c
                """).param("contractId", contractId).param("userId", userId)
                .query((row, index) -> new RetakeTarget(row.getObject("id", UUID.class),
                        row.getString("processing_status"), row.getBoolean("has_result")))
                .optional().orElseThrow(() -> new UploadException(
                        HttpStatus.NOT_FOUND, "CONTRACT_NOT_FOUND", "계약서를 찾을 수 없어요."));
        return registerAttempt(userId, null, target, request.previousAttemptId(),
                request.files(), request.consentDocumentIds());
    }

    private Receipt registerAttempt(UUID userId, String title, RetakeTarget target, UUID previousAttemptId,
                                    List<UploadedFile> inputFiles, List<UUID> inputConsents) {
        List<UploadedFile> files = orderedFiles(inputFiles);
        Set<UUID> consentIds = consentIds(inputConsents);
        List<UUID> ids = files.stream().map(UploadedFile::uploadId).toList();
        Map<UUID, IssuedUpload> byId = lockUploads(userId, ids);
        List<IssuedUpload> issued = files.stream().map(file -> {
            IssuedUpload upload = byId.get(file.uploadId());
            if (upload == null || upload.bucket() == null || !file.objectUrl().equals(upload.objectUrl())) {
                throw UploadException.conflict("UPLOAD_MISMATCH", "발급된 업로드 정보를 확인해 주세요.");
            }
            return upload;
        }).toList();

        if (issued.stream().anyMatch(upload -> upload.status().equals("CONSUMED"))) {
            return replay(userId, ids, title, target, previousAttemptId, consentIds);
        }
        if (target != null) {
            validateRetake(target, previousAttemptId);
        }
        UUID processingConsent = validateConsent(consentIds);
        if (issued.stream().anyMatch(upload -> !processingConsent.equals(upload.consentId()))) {
            throw UploadException.changedConsent();
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (issued.stream().anyMatch(upload -> !upload.status().equals("ISSUED") || !upload.expiresAt().isAfter(now))) {
            throw UploadException.conflict("UPLOAD_EXPIRED", "업로드 권한이 만료됐어요. 파일을 다시 올려 주세요.");
        }
        if (issued.size() > 1 && issued.stream().anyMatch(upload -> PDF.equals(upload.fileType()))) {
            throw UploadException.invalid("files", "PDF 한 건 또는 사진 여러 장을 올려 주세요.");
        }
        for (IssuedUpload upload : issued) {
            storage.verify(upload.bucket(), upload.objectKey(), upload.fileType(), upload.fileSizeBytes());
        }

        UUID contractId = target == null ? db.sql("""
                INSERT INTO contracts (user_id, title) VALUES (:userId, :title) RETURNING id
                """).param("userId", userId).param("title", title).query(UUID.class).single() : target.id();
        UUID attemptId = db.sql("""
                INSERT INTO ocr_results (contract_id, attempt_no, parent_ocr_result_id)
                SELECT :contractId, COALESCE(MAX(attempt_no), 0) + 1, :previousAttemptId
                FROM ocr_results WHERE contract_id = :contractId
                RETURNING id
                """).param("contractId", contractId).param("previousAttemptId", previousAttemptId)
                .query(UUID.class).single();

        for (int index = 0; index < issued.size(); index++) {
            insertFile(contractId, attemptId, issued.get(index), index + 1);
        }
        for (UUID consentId : consentIds) {
            db.sql("""
                    INSERT INTO user_consents
                        (user_id, consent_document_id, contract_id, ocr_result_id, consent_status, agreed_at)
                    VALUES (:userId, :consentId, :contractId, :attemptId, 'AGREED', CURRENT_TIMESTAMP)
                    """).param("userId", userId).param("consentId", consentId).param("contractId", contractId)
                    .param("attemptId", attemptId).update();
        }
        db.sql("""
                UPDATE uploads SET status = 'CONSUMED', updated_at = CURRENT_TIMESTAMP WHERE id IN (:ids)
                """).param("ids", ids).update();
        if (target != null) {
            db.sql("""
                    UPDATE ocr_results SET superseded_analysis_status = :status
                    WHERE id = :previousAttemptId AND contract_id = :contractId
                    """).param("status", target.status()).param("previousAttemptId", previousAttemptId)
                    .param("contractId", contractId).update();
            db.sql("""
                    UPDATE contracts SET processing_status = 'UPLOADED', updated_at = CURRENT_TIMESTAMP
                    WHERE id = :contractId
                    """).param("contractId", contractId).update();
        }
        events.publishEvent(new OcrRequested(contractId, attemptId, issued.size()));
        return new Receipt(new Registration(contractId, attemptId, "UPLOADED",
                target != null && target.hasResult()), false);
    }

    private void validateRetake(RetakeTarget target, UUID previousAttemptId) {
        if (IN_PROGRESS.contains(target.status())) {
            throw UploadException.conflict("ANALYSIS_IN_PROGRESS", "이미 계약서를 분석하고 있어요.");
        }
        if (!"RETAKE_REQUIRED".equals(target.status()) && !"FAILED".equals(target.status())) {
            throw UploadException.conflict("RETAKE_NOT_ALLOWED", "다시 올릴 수 있는 분석 상태가 아니에요.");
        }
        var latestAttempt = db.sql("""
                SELECT id FROM ocr_results
                WHERE contract_id = :contractId AND status = 'ACTIVE' AND deleted_at IS NULL
                ORDER BY attempt_no DESC LIMIT 1
                """).param("contractId", target.id()).query(UUID.class).optional();
        if (latestAttempt.filter(previousAttemptId::equals).isEmpty()) {
            throw UploadException.conflict("ANALYSIS_ATTEMPT_CHANGED", "최신 분석 상태를 확인한 뒤 다시 올려 주세요.");
        }
    }

    Map<UUID, IssuedUpload> lockUploads(UUID userId, List<UUID> ids) {
        return db.sql("""
                SELECT id, consent_document_id, status, expires_at, storage_bucket, object_key, object_url,
                       display_name, file_type, file_size_bytes
                FROM uploads
                WHERE id IN (:ids) AND user_id = :userId AND deleted_at IS NULL
                ORDER BY id FOR UPDATE
                """).param("ids", ids).param("userId", userId)
                .query((row, index) -> new IssuedUpload(
                        row.getObject("id", UUID.class), row.getObject("consent_document_id", UUID.class),
                        row.getString("status"), row.getObject("expires_at", OffsetDateTime.class),
                        row.getString("storage_bucket"), row.getString("object_key"), row.getString("object_url"),
                        row.getString("display_name"), row.getString("file_type"), row.getLong("file_size_bytes")))
                .stream().collect(Collectors.toMap(IssuedUpload::id, Function.identity()));
    }

    private void insertFile(UUID contractId, UUID attemptId, IssuedUpload upload, int order) {
        db.sql("""
                INSERT INTO contract_files (contract_id, ocr_result_id, upload_id, object_key, original_file_name,
                                            file_type, file_size_bytes, upload_order)
                VALUES (:contractId, :attemptId, :uploadId, :key, :name, :type, :size, :position)
                """)
                .param("contractId", contractId).param("attemptId", attemptId).param("uploadId", upload.id())
                .param("key", upload.objectKey()).param("name", upload.displayName()).param("type", upload.fileType())
                .param("size", upload.fileSizeBytes()).param("position", order).update();
    }

    private Receipt replay(UUID userId, List<UUID> ids, String title, RetakeTarget target,
                           UUID previousAttemptId, Set<UUID> consentIds) {
        UUID targetId = target == null ? null : target.id();
        Registration prior = db.sql("""
                SELECT c.id, f.ocr_result_id, COALESCE(o.superseded_analysis_status, c.processing_status) AS processing_status,
                       r.id IS NOT NULL AS has_result
                """ + PublishedResult.FROM_CONTRACT + """
                JOIN contract_files f ON c.id = f.contract_id
                JOIN ocr_results o ON o.contract_id = c.id AND o.id = f.ocr_result_id
                WHERE f.upload_id = :uploadId AND c.user_id = :userId
                  AND c.status IN ('ACTIVE', 'PRIVATE') AND c.deleted_at IS NULL
                  AND o.parent_ocr_result_id IS NOT DISTINCT FROM CAST(:previousAttemptId AS uuid)
                  AND (CASE WHEN CAST(:targetId AS uuid) IS NULL
                            THEN COALESCE(c.registration_title, c.title, '') = :title ELSE c.id = :targetId END)
                """).param("uploadId", ids.getFirst()).param("userId", userId).param("title", title)
                .param("targetId", targetId).param("previousAttemptId", previousAttemptId)
                .query((row, index) -> new Registration(row.getObject("id", UUID.class),
                        row.getObject("ocr_result_id", UUID.class), row.getString("processing_status"),
                        row.getBoolean("has_result")))
                .optional().orElseThrow(ContractUploadService::alreadyUsed);
        List<UUID> priorIds = db.sql("""
                SELECT upload_id FROM contract_files WHERE ocr_result_id = :attemptId ORDER BY upload_order
                """).param("attemptId", prior.analysisAttemptId()).query(UUID.class).list();
        Set<UUID> priorConsents = db.sql("""
                SELECT consent_document_id FROM user_consents
                WHERE contract_id = :contractId AND consent_status = 'AGREED' AND deleted_at IS NULL
                  AND (ocr_result_id = :attemptId OR (ocr_result_id IS NULL AND :initial))
                """).param("contractId", prior.contractId()).param("attemptId", prior.analysisAttemptId())
                .param("initial", target == null).query(UUID.class).set();
        if (!ids.equals(priorIds) || !consentIds.equals(priorConsents)) {
            throw alreadyUsed();
        }
        return new Receipt(prior, true);
    }

    UUID validateConsent(Set<UUID> consentIds) {
        Map<String, UUID> current = db.sql("""
                SELECT DISTINCT ON (document_type) document_type, id
                FROM consent_documents
                WHERE document_type IN ('CONTRACT_PROCESSING', 'EXPERT_SHARING', 'RESEARCH_USE')
                  AND status = 'ACTIVE' AND deleted_at IS NULL AND effective_at <= CURRENT_TIMESTAMP
                ORDER BY document_type, effective_at DESC, created_at DESC, id DESC
                """).query((row, index) -> Map.entry(row.getString("document_type"), row.getObject("id", UUID.class)))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        UUID processing = current.get(CONTRACT_PROCESSING);
        if (processing == null || !consentIds.contains(processing) || !current.values().containsAll(consentIds)) {
            throw UploadException.changedConsent();
        }
        return processing;
    }

    private static List<UploadedFile> orderedFiles(List<UploadedFile> input) {
        if (input == null || input.isEmpty() || input.stream().anyMatch(file -> file == null
                || file.uploadId() == null || file.objectUrl() == null || file.objectUrl().isBlank()
                || file.uploadOrder() == null)) {
            throw UploadException.invalid("files", "업로드한 파일과 순서를 확인해 주세요.");
        }
        List<UploadedFile> ordered = input.stream().sorted(Comparator.comparing(UploadedFile::uploadOrder)).toList();
        Set<UUID> unique = new HashSet<>();
        for (int index = 0; index < ordered.size(); index++) {
            UploadedFile file = ordered.get(index);
            if (file.uploadOrder() != index + 1 || !unique.add(file.uploadId())) {
                throw UploadException.invalid("files", "중복 파일 없이 1부터 이어지는 파일 순서를 보내 주세요.");
            }
        }
        return ordered;
    }

    private static Set<UUID> consentIds(List<UUID> input) {
        if (input == null || input.isEmpty() || input.stream().anyMatch(id -> id == null)) {
            throw UploadException.invalidConsent();
        }
        Set<UUID> unique = Set.copyOf(input);
        if (unique.size() != input.size()) {
            throw UploadException.invalidConsent();
        }
        return unique;
    }

    private static UploadException alreadyUsed() {
        return UploadException.conflict("UPLOAD_ALREADY_USED", "이미 등록에 사용한 업로드예요.");
    }

    private record RetakeTarget(UUID id, String status, boolean hasResult) {}

    record OcrRequested(UUID contractId, UUID attemptId, int fileCount) {}

    record IssuedUpload(UUID id, UUID consentId, String status, OffsetDateTime expiresAt, String bucket,
                                String objectKey, String objectUrl, String displayName, String fileType,
                                long fileSizeBytes) {}
}
