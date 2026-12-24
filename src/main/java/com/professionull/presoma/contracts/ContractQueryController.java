package com.professionull.presoma.contracts;

import com.professionull.presoma.api.Envelope;
import com.professionull.presoma.auth.AuthService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@Profile("postgres")
public class ContractQueryController {
    private static final Set<String> ANALYSIS_STATES = Set.of("UPLOADED", "OCR_PROCESSING", "EXTRACTING",
            "REVIEWING", "RETAKE_REQUIRED", "COMPLETED", "FAILED");
    private static final String PUBLISHED_RESULT = PublishedResult.FROM_CONTRACT;

    private final AuthService auth;
    private final JdbcClient db;
    private final ObjectMapper json;

    public ContractQueryController(AuthService auth, JdbcClient db, ObjectMapper json) {
        this.auth = auth;
        this.db = db;
        this.json = json;
    }

    public record TitleChange(String title) {}
    public record UpdatedTitle(UUID contractId, String title) {}

    @PatchMapping("/api/v1/contracts/{contractId}")
    public ResponseEntity<Envelope<UpdatedTitle>> rename(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("contractId") UUID contractId, @RequestBody TitleChange request) {
        UUID userId = auth.currentMember(authorization).id();
        String title = request.title() == null ? "" : request.title().strip();
        if (title.isBlank() || title.length() > 255 || title.chars().anyMatch(Character::isISOControl)) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "계약서 제목을 확인해 주세요.");
        }
        int changed = db.sql("""
                UPDATE contracts SET registration_title = COALESCE(registration_title, title, ''),
                       title = :title, updated_at = now()
                WHERE id = :id AND user_id = :userId AND deleted_at IS NULL AND status IN ('ACTIVE', 'PRIVATE')
                """).param("title", title).param("id", contractId).param("userId", userId).update();
        if (changed == 0) {
            return error(HttpStatus.NOT_FOUND, "CONTRACT_NOT_FOUND", "계약서를 찾을 수 없어요.");
        }
        return ResponseEntity.ok(Envelope.ok(new UpdatedTitle(contractId, title)));
    }

    @GetMapping("/api/contracts")
    public Envelope<List<ContractSummary>> list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        UUID userId = auth.currentMember(authorization).id();
        return Envelope.ok(db.sql("""
                SELECT id, title, processing_status, created_at
                FROM contracts
                WHERE user_id = :userId AND deleted_at IS NULL AND status IN ('ACTIVE', 'PRIVATE')
                ORDER BY created_at DESC, id DESC
                """)
                .param("userId", userId)
                .query((row, index) -> new ContractSummary(row.getObject("id", UUID.class),
                        row.getString("title"), row.getString("processing_status"),
                        row.getObject("created_at", OffsetDateTime.class)))
                .list());
    }

    @GetMapping("/api/v1/contracts")
    public ResponseEntity<Envelope<ContractPage>> page(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        UUID userId = auth.currentMember(authorization).id();
        if (page < 0 || size < 1 || size > 100 || (status != null && !ANALYSIS_STATES.contains(status))) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "조회 조건을 확인해 주세요.");
        }
        var rows = db.sql("""
                SELECT c.id, c.title, c.processing_status, c.created_at, r.id AS review_id, r.completed_at,
                       d.lease_type, d.deposit_amount, d.monthly_rent_amount, d.maintenance_fee_amount
                """ + PUBLISHED_RESULT + """
                WHERE c.user_id = :userId AND c.deleted_at IS NULL AND c.status IN ('ACTIVE', 'PRIVATE')
                  AND (CAST(:status AS text) IS NULL OR c.processing_status = :status)
                ORDER BY c.created_at DESC, c.id DESC
                LIMIT :limit OFFSET :offset
                """)
                .param("userId", userId).param("status", status, java.sql.Types.VARCHAR)
                .param("limit", size + 1).param("offset", (long) page * size)
                .query((row, index) -> {
                    boolean hasResult = row.getObject("review_id") != null;
                    var summary = hasResult ? new LeaseSummary(row.getString("lease_type"),
                            row.getObject("deposit_amount", Long.class), row.getObject("monthly_rent_amount", Long.class),
                            row.getObject("maintenance_fee_amount", Long.class)) : null;
                    return new ContractItem(row.getObject("id", UUID.class), row.getString("title"),
                            row.getString("processing_status"), hasResult, row.getObject("created_at", OffsetDateTime.class),
                            row.getObject("completed_at", OffsetDateTime.class), summary);
                }).list();
        boolean hasNext = rows.size() > size;
        var items = hasNext ? rows.subList(0, size) : rows;
        return ResponseEntity.ok(Envelope.ok(new ContractPage(items, page, size, hasNext)));
    }

    public record CreateQuestion(String questionText) {}
    public record Question(UUID id, String source, UUID contractReviewId, String findingId, String field,
                           String questionText, String evidence, int displayOrder) {}

    private static final String OWNED_CONTRACT = """
            SELECT id FROM contracts
            WHERE id = :id AND user_id = :userId AND status IN ('ACTIVE', 'PRIVATE') AND deleted_at IS NULL
            """;

    @GetMapping("/api/v1/contracts/{id}/questions")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Envelope<List<Question>>> questions(@PathVariable("id") UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        UUID userId = auth.currentMember(authorization).id();
        if (db.sql(OWNED_CONTRACT).param("id", id).param("userId", userId).query(UUID.class).optional().isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "CONTRACT_NOT_FOUND", "계약서를 찾을 수 없어요.");
        }
        var questions = db.sql("""
                SELECT q.id, q.source, q.contract_review_id, q.finding_id, q.field, q.question_text, q.evidence, q.display_order
                """ + PUBLISHED_RESULT + """
                JOIN contract_questions q ON q.contract_id = c.id
                WHERE c.id = :id AND q.status = 'ACTIVE' AND q.deleted_at IS NULL
                  AND (q.source = 'USER' OR q.contract_review_id = r.id)
                ORDER BY q.source, q.display_order
                """).param("id", id).query(Question.class).list();
        return ResponseEntity.ok(Envelope.ok(questions));
    }

    @PostMapping("/api/v1/contracts/{id}/questions")
    @Transactional
    public ResponseEntity<Envelope<Question>> addQuestion(@PathVariable("id") UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody CreateQuestion request) {
        UUID userId = auth.currentMember(authorization).id();
        if (request.questionText() == null || request.questionText().isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_INPUT", "질문 내용을 입력해 주세요.");
        }
        String text = request.questionText().strip();
        // 같은 계약서에서 동시에 추가해도 표시 순서가 겹치지 않도록 직렬화한다.
        if (db.sql(OWNED_CONTRACT + " FOR UPDATE").param("id", id).param("userId", userId)
                .query(UUID.class).optional().isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "CONTRACT_NOT_FOUND", "계약서를 찾을 수 없어요.");
        }
        var existing = db.sql("""
                SELECT id, source, contract_review_id, finding_id, field, question_text, evidence, display_order
                FROM contract_questions
                WHERE contract_id = :id AND source = 'USER' AND status = 'ACTIVE'
                  AND deleted_at IS NULL AND question_text = :text
                """).param("id", id).param("text", text).query(Question.class).optional();
        if (existing.isPresent()) {
            return ResponseEntity.ok(Envelope.ok(existing.get()));
        }
        var added = db.sql("""
                INSERT INTO contract_questions (contract_id, source, question_text, display_order)
                SELECT :id, 'USER', :text, COALESCE(MAX(display_order), 0) + 1
                FROM contract_questions WHERE contract_id = :id AND source = 'USER'
                RETURNING id, source, contract_review_id, finding_id, field, question_text, evidence, display_order
                """).param("id", id).param("text", text).query(Question.class).single();
        return ResponseEntity.status(HttpStatus.CREATED).body(Envelope.ok(added));
    }

    @DeleteMapping("/api/v1/contracts/{id}/questions/{questionId}")
    public ResponseEntity<Envelope<Void>> deleteQuestion(@PathVariable("id") UUID id,
            @PathVariable("questionId") UUID questionId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        UUID userId = auth.currentMember(authorization).id();
        int deleted = db.sql("""
                UPDATE contract_questions q
                SET status = 'DELETED', deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                FROM contracts c
                WHERE c.id = :id AND c.user_id = :userId AND c.status IN ('ACTIVE', 'PRIVATE')
                  AND c.deleted_at IS NULL AND q.contract_id = c.id AND q.id = :questionId
                  AND q.source = 'USER' AND q.status = 'ACTIVE' AND q.deleted_at IS NULL
                """).param("id", id).param("userId", userId).param("questionId", questionId).update();
        if (deleted == 0) {
            return error(HttpStatus.NOT_FOUND, "QUESTION_NOT_FOUND", "질문을 찾을 수 없어요.");
        }
        return ResponseEntity.noContent().build();
    }

    public record ContractPage(List<ContractItem> items, int page, int size, boolean hasNext) {}
    public record ContractItem(UUID contractId, String title, String analysisStatus, boolean hasResult,
                               OffsetDateTime createdAt, OffsetDateTime analyzedAt, LeaseSummary summary) {}
    public record LeaseSummary(String leaseType, Long deposit, Long monthlyRent, Long maintenanceFee) {}

    @GetMapping("/api/v1/contracts/{contractId}")
    public ResponseEntity<Envelope<ContractStatus>> status(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("contractId") UUID contractId) {
        UUID userId = auth.currentMember(authorization).id();
        return db.sql("""
                SELECT c.processing_status, c.created_at, c.updated_at, r.id IS NOT NULL AS has_result,
                       r.completed_at AS analyzed_at, o.id AS attempt_id, o.processing_status AS ocr_status, o.error_code,
                       CASE WHEN c.processing_status = 'RETAKE_REQUIRED' THEN o.retake_pages END AS retake_pages
                """ + PUBLISHED_RESULT + """
                LEFT JOIN LATERAL (
                    SELECT id, processing_status, retake_pages, error_code FROM ocr_results
                    WHERE contract_id = c.id AND status = 'ACTIVE' AND deleted_at IS NULL
                    ORDER BY attempt_no DESC LIMIT 1
                ) o ON true
                WHERE c.id = :contractId AND c.user_id = :userId
                  AND c.deleted_at IS NULL AND c.status IN ('ACTIVE', 'PRIVATE')
                """)
                .param("contractId", contractId).param("userId", userId)
                .query((row, index) -> {
                    String pages = row.getString("retake_pages");
                    String status = row.getString("processing_status");
                    return new ContractStatus(contractId, row.getObject("attempt_id", UUID.class), status,
                            row.getBoolean("has_result"), row.getObject("created_at", OffsetDateTime.class),
                            row.getObject("updated_at", OffsetDateTime.class),
                            row.getObject("analyzed_at", OffsetDateTime.class),
                            failureFor(status, row.getString("ocr_status"), row.getString("error_code")),
                            pages == null ? json.createArrayNode() : json.readTree(pages));
                }).optional()
                .map(status -> ResponseEntity.ok(Envelope.ok(status)))
                .orElseGet(() -> error(HttpStatus.NOT_FOUND, "CONTRACT_NOT_FOUND", "계약서를 찾을 수 없어요."));
    }

    @GetMapping("/api/contracts/{id}/analysis")
    public ResponseEntity<Envelope<Analysis>> analysis(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("id") UUID contractId) {
        UUID userId = auth.currentMember(authorization).id();
        var result = db.sql("""
                SELECT c.title, c.processing_status, r.id AS review_id, r.summary, r.findings, r.completed_at,
                       d.property_type, d.property_address_masked, d.deposit_amount,
                       d.monthly_rent_amount, d.maintenance_fee_amount
                """ + PUBLISHED_RESULT + """
                WHERE c.id = :contractId AND c.user_id = :userId
                  AND c.deleted_at IS NULL AND c.status IN ('ACTIVE', 'PRIVATE')
                """)
                .param("contractId", contractId)
                .param("userId", userId)
                .query((row, index) -> new Analysis(contractId, row.getString("title"),
                        row.getString("processing_status"), row.getObject("review_id", UUID.class),
                        row.getString("summary"), readFindings(row.getString("findings")),
                        row.getObject("completed_at", OffsetDateTime.class),
                        new ContractConditions(row.getString("property_type"), row.getString("property_address_masked"),
                                row.getObject("deposit_amount", Long.class), row.getObject("monthly_rent_amount", Long.class),
                                row.getObject("maintenance_fee_amount", Long.class))))
                .optional();

        if (result.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "CONTRACT_NOT_FOUND", "계약서를 찾을 수 없어요.");
        }
        if (result.get().reviewId() == null) {
            return error(HttpStatus.CONFLICT, "ANALYSIS_NOT_READY", "공개된 분석 결과가 아직 없어요.");
        }
        return ResponseEntity.ok(Envelope.ok(result.get()));
    }

    private JsonNode readFindings(String text) {
        return text == null ? json.createArrayNode() : json.readTree(text);
    }

    private static <T> ResponseEntity<Envelope<T>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Envelope.failure(code, message, List.of()));
    }

    private static AnalysisFailure failureFor(String analysisStatus, String ocrStatus, String ocrError) {
        if (!"FAILED".equals(analysisStatus)) {
            return null;
        }
        if ("FAILED".equals(ocrStatus)) {
            if ("OCR_MULTIPLE_FILES_UNSUPPORTED".equals(ocrError)) {
                return new AnalysisFailure("OCR_FAILED", "여러 장은 PDF 한 파일로 합쳐서 다시 올려 주세요.");
            }
            return new AnalysisFailure("OCR_FAILED", "계약서 내용을 읽지 못했어요. 선명한 파일로 다시 시도해 주세요.");
        }
        return new AnalysisFailure("ANALYSIS_FAILED", "계약서를 분석하지 못했어요. 다시 시도해 주세요.");
    }

    public record ContractStatus(UUID contractId, UUID analysisAttemptId, String analysisStatus, boolean hasResult,
                                 OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime analyzedAt,
                                 AnalysisFailure failure, JsonNode retakePages) {}
    public record AnalysisFailure(String code, String message) {}
    public record ContractSummary(UUID id, String title, String processingStatus, OffsetDateTime createdAt) {}
    public record ContractConditions(String propertyType, String propertyAddressMasked, Long depositAmount,
                                     Long monthlyRentAmount, Long maintenanceFeeAmount) {}
    public record Analysis(UUID contractId, String title, String processingStatus, UUID reviewId, String summary,
                           JsonNode findings, OffsetDateTime completedAt, ContractConditions conditions) {}
}
