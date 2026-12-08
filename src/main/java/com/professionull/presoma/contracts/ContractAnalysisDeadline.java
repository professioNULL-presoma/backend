package com.professionull.presoma.contracts;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

final class ContractAnalysisDeadline {
    private static final Logger log = LoggerFactory.getLogger(ContractAnalysisDeadline.class);
    private static final int PAGE_SIZE = 100;
    static final int RECOVERY_LOCK_WAIT_MILLIS = 50;
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final Duration timeout;
    private final boolean extractEnabled;
    private UUID recoveryCursor;

    ContractAnalysisDeadline(JdbcClient db, PlatformTransactionManager transactions, Duration timeout,
                             boolean extractEnabled) {
        if (timeout.toMillis() < 1) {
            throw new IllegalArgumentException("ANALYSIS_TIMEOUT must be at least one millisecond");
        }
        this.db = db;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.timeout = timeout;
        this.extractEnabled = extractEnabled;
    }

    Instant expiresAt(UUID attemptId) {
        return db.sql("SELECT created_at FROM ocr_results WHERE id = :id").param("id", attemptId)
                .query(OffsetDateTime.class).single().toInstant().plus(timeout);
    }

    Duration remaining(Instant end) {
        Instant databaseNow = db.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
        return Duration.between(databaseNow, end);
    }

    long requireTimeRemaining(Instant end, String failureCode) {
        long millis = remaining(end).toMillis();
        if (millis <= 0) {
            throw new FastApiClient.Failure(failureCode);
        }
        return millis;
    }

    void limitLockWait(long millis) {
        db.sql("SELECT set_config('lock_timeout', :value, true)")
                .param("value", Math.min(millis, Integer.MAX_VALUE) + "ms").query(String.class).single();
    }

    // Called inside the worker's transaction, before claiming or publishing.
    boolean lockOpen(UUID contractId, UUID attemptId, String stage) {
        if (!ContractAnalysisState.lockCurrent(db, contractId, attemptId, stage)) {
            return false;
        }
        if (remaining(expiresAt(attemptId)).isPositive()) {
            return true;
        }
        expireLocked(contractId, attemptId, stage);
        return false;
    }

    @Scheduled(fixedDelayString = "${ANALYSIS_RECOVERY_INTERVAL:PT10S}")
    void recover() {
        // Page by a stable key so even a full page of persistently failing rows cannot starve later contracts.
        var expired = db.sql("""
                SELECT c.id, o.id AS attempt_id, c.processing_status
                FROM contracts c
                JOIN LATERAL (SELECT id, created_at FROM ocr_results
                    WHERE contract_id = c.id AND status = 'ACTIVE' AND deleted_at IS NULL
                    ORDER BY attempt_no DESC LIMIT 1) o ON true
                WHERE c.deleted_at IS NULL AND c.status IN ('ACTIVE','PRIVATE')
                  AND (CAST(:cursor AS uuid) IS NULL OR c.id > :cursor)
                  AND o.created_at <= statement_timestamp() - :millis * interval '1 millisecond'
                  AND (c.processing_status IN ('UPLOADED','OCR_PROCESSING','REVIEWING')
                       OR (:extract AND c.processing_status = 'EXTRACTING' AND NOT EXISTS (
                            SELECT 1 FROM contract_details WHERE ocr_result_id = o.id
                            AND extraction_status = 'COMPLETED' AND status = 'ACTIVE' AND deleted_at IS NULL)))
                ORDER BY c.id LIMIT :limit
                """).param("cursor", recoveryCursor).param("millis", timeout.toMillis())
                .param("extract", extractEnabled).param("limit", PAGE_SIZE)
                .query((row, index) -> new Attempt(row.getObject("id", UUID.class),
                        row.getObject("attempt_id", UUID.class), row.getString("processing_status"))).list();
        for (var attempt : expired) {
            try {
                transaction.executeWithoutResult(status -> {
                    // A busy contract or detail can be retried on the next pass.
                    limitLockWait(RECOVERY_LOCK_WAIT_MILLIS);
                    lockOpen(attempt.contractId(), attempt.attemptId(), attempt.stage());
                });
            } catch (RuntimeException exception) {
                log.warn("Could not recover analysis attempt {} ({})", attempt.attemptId(), exception.getClass().getSimpleName());
            }
        }
        recoveryCursor = expired.size() == PAGE_SIZE ? expired.getLast().contractId() : null;
    }

    private void expireLocked(UUID contractId, UUID attemptId, String stage) {
        if ("EXTRACTING".equals(stage)) {
            // A completed detail is a legitimate stopping point when extraction is the final enabled stage.
            if (db.sql("""
                    SELECT EXISTS (SELECT 1 FROM contract_details WHERE ocr_result_id = :id
                        AND extraction_status = 'COMPLETED' AND status = 'ACTIVE' AND deleted_at IS NULL)
                    """).param("id", attemptId).query(Boolean.class).single()) {
                return;
            }
            db.sql("""
                    UPDATE contract_details SET extraction_status = 'FAILED', updated_at = CURRENT_TIMESTAMP
                    WHERE ocr_result_id = :id AND extraction_status IN ('PENDING','PROCESSING')
                      AND status = 'ACTIVE' AND deleted_at IS NULL
                    """).param("id", attemptId).update();
        } else if ("REVIEWING".equals(stage)) {
            db.sql("""
                    UPDATE contract_reviews r SET result_status = 'FAILED', error_code = 'ANALYSIS_TIMEOUT',
                           completed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                    FROM contract_details d WHERE r.contract_detail_id = d.id AND d.ocr_result_id = :id
                      AND r.result_status IN ('PENDING','PROCESSING') AND r.status = 'ACTIVE' AND r.deleted_at IS NULL
                    """).param("id", attemptId).update();
        } else {
            db.sql("""
                    UPDATE ocr_results SET processing_status = 'FAILED', error_code = 'ANALYSIS_TIMEOUT',
                           completed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                    WHERE id = :id AND processing_status IN ('PENDING','PROCESSING')
                    """).param("id", attemptId).update();
        }
        ContractAnalysisState.updateContract(db, contractId, "FAILED");
    }

    private record Attempt(UUID contractId, UUID attemptId, String stage) {}
}
