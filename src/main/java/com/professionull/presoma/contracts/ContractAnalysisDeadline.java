package com.professionull.presoma.contracts;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class ContractAnalysisDeadline {
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final Duration timeout;
    private final boolean extractEnabled;

    ContractAnalysisDeadline(JdbcClient db, PlatformTransactionManager transactions, Duration timeout,
                             boolean extractEnabled) {
        if (timeout.toMillis() < 1) {
            throw new IllegalArgumentException("ANALYSIS_TIMEOUT must be at least one millisecond");
        }
        this.db = db;
        this.transaction = new TransactionTemplate(transactions);
        this.timeout = timeout;
        this.extractEnabled = extractEnabled;
    }

    Instant expiresAt(UUID attemptId) {
        return db.sql("SELECT created_at FROM ocr_results WHERE id = :id").param("id", attemptId)
                .query(OffsetDateTime.class).single().toInstant().plus(timeout);
    }

    // Called inside the worker's transaction, before claiming or publishing.
    boolean lockOpen(UUID contractId, UUID attemptId, String stage) {
        if (!ContractAnalysisState.lockCurrent(db, contractId, attemptId, stage)) {
            return false;
        }
        if (Instant.now().isBefore(expiresAt(attemptId))) {
            return true;
        }
        expireLocked(contractId, attemptId, stage);
        return false;
    }

    @Scheduled(fixedDelayString = "${ANALYSIS_RECOVERY_INTERVAL:PT10S}")
    void recover() {
        transaction.executeWithoutResult(status -> {
            // Skip rows in use by another worker. Re-read the latest attempt after locking the contract.
            var expired = db.sql("""
                    SELECT c.id, o.id AS attempt_id, c.processing_status
                    FROM contracts c
                    JOIN LATERAL (SELECT id, created_at FROM ocr_results
                        WHERE contract_id = c.id AND status = 'ACTIVE' AND deleted_at IS NULL
                        ORDER BY attempt_no DESC LIMIT 1) o ON true
                    WHERE c.deleted_at IS NULL AND c.status IN ('ACTIVE','PRIVATE')
                      AND o.created_at <= :cutoff
                      AND (c.processing_status IN ('UPLOADED','OCR_PROCESSING')
                           OR (:extract AND c.processing_status = 'EXTRACTING' AND NOT EXISTS (
                                SELECT 1 FROM contract_details WHERE ocr_result_id = o.id
                                AND extraction_status = 'COMPLETED' AND status = 'ACTIVE' AND deleted_at IS NULL)))
                    ORDER BY o.created_at, c.id LIMIT 100 FOR UPDATE OF c SKIP LOCKED
                    """).param("cutoff", OffsetDateTime.now().minus(timeout)).param("extract", extractEnabled)
                    .query((row, index) -> new Attempt(row.getObject("id", UUID.class),
                            row.getObject("attempt_id", UUID.class), row.getString("processing_status"))).list();
            for (var attempt : expired) {
                lockOpen(attempt.contractId(), attempt.attemptId(), attempt.stage());
            }
        });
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
