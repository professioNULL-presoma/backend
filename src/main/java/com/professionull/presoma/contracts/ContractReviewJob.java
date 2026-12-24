package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.ContractExtractJob.ExtractCompleted;
import com.professionull.presoma.contracts.FastApiClient.Failure;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

final class ContractReviewJob {
    private static final Logger log = LoggerFactory.getLogger(ContractReviewJob.class);
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final ContractAnalysisDeadline deadline;
    private final Executor executor;
    private final FastApiReviewClient client;

    ContractReviewJob(JdbcClient db, PlatformTransactionManager transactions, Executor executor,
                      FastApiReviewClient client, ContractAnalysisDeadline deadline) {
        this.db = db;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.deadline = deadline;
        this.executor = executor;
        this.client = client;
    }

    @TransactionalEventListener
    public void onExtractCompleted(ExtractCompleted extraction) {
        Optional<UUID> id;
        try {
            id = transaction.execute(status -> {
                limitAttemptLockWait(extraction);
                if (!deadline.lockOpen(extraction.contractId(), extraction.attemptId(), "REVIEWING")) {
                    return Optional.empty();
                }
                return db.sql("""
                        INSERT INTO contract_reviews (contract_id, contract_detail_id, revision_no, result_status, started_at)
                        SELECT contract_id, id, 1, 'PROCESSING', CURRENT_TIMESTAMP FROM contract_details
                        WHERE id = :detail AND contract_id = :contract AND ocr_result_id = :attempt
                          AND extraction_status = 'COMPLETED' AND status = 'ACTIVE' AND deleted_at IS NULL
                        ON CONFLICT (contract_detail_id, revision_no) DO NOTHING RETURNING id
                        """).param("contract", extraction.contractId()).param("detail", extraction.detailId())
                        .param("attempt", extraction.attemptId()).query(UUID.class).optional();
            });
        } catch (RuntimeException exception) {
            log.error("Could not reserve review for detail {} ({})", extraction.detailId(), exception.getClass().getSimpleName());
            transaction.executeWithoutResult(status -> {
                limitAttemptLockWait(extraction);
                if (deadline.lockOpen(extraction.contractId(), extraction.attemptId(), "REVIEWING")) {
                    db.sql("""
                            UPDATE contracts SET processing_status = 'FAILED', updated_at = CURRENT_TIMESTAMP
                            WHERE id = :contract AND NOT EXISTS (SELECT 1 FROM contract_reviews
                                WHERE contract_detail_id = :detail AND revision_no = 1)
                            """).param("contract", extraction.contractId()).param("detail", extraction.detailId()).update();
                }
            });
            return;
        }
        id.ifPresent(reviewId -> {
            var request = new ReviewRequested(reviewId, extraction);
            try {
                executor.execute(() -> process(request));
            } catch (RejectedExecutionException exception) {
                fail(request, "REVIEW_QUEUE_FULL");
            }
        });
    }

    private void process(ReviewRequested request) {
        try {
            var source = request.extraction();
            var result = client.review(source.pages(), source.contract(), deadline.expiresAt(source.attemptId()));
            transaction.executeWithoutResult(status -> publish(request, result));
        } catch (Failure failure) {
            fail(request, failure.getMessage());
        } catch (RuntimeException exception) {
            fail(request, "REVIEW_INTERNAL_ERROR");
        }
    }

    private boolean lockCurrent(ReviewRequested request) {
        var source = request.extraction();
        return deadline.lockOpen(source.contractId(), source.attemptId(), "REVIEWING");
    }

    private void publish(ReviewRequested request, JsonNode result) {
        var source = request.extraction();
        Instant end = deadline.expiresAt(source.attemptId());
        deadline.limitLockWait(deadline.requireTimeRemaining(end, "REVIEW_TIMEOUT"));
        if (!ContractAnalysisState.lockCurrent(db, source.contractId(), source.attemptId(), "REVIEWING")) {
            markFailed(request.id(), "REVIEW_SUPERSEDED");
            return;
        }
        deadline.limitLockWait(deadline.requireTimeRemaining(end, "REVIEW_TIMEOUT"));
        boolean processing = db.sql("""
                SELECT id FROM contract_reviews WHERE id = :id AND contract_detail_id = :detail
                  AND result_status = 'PROCESSING' AND status = 'ACTIVE' AND deleted_at IS NULL FOR UPDATE
                """).param("id", request.id()).param("detail", source.detailId()).query(UUID.class).optional().isPresent();
        if (!processing) {
            return;
        }
        deadline.limitLockWait(deadline.requireTimeRemaining(end, "REVIEW_TIMEOUT"));
        var meta = result.get("meta");
        // Completing this row also creates its AI questions through the V6 trigger.
        int updated = db.sql("""
                UPDATE contract_reviews SET result_status = 'COMPLETED', summary = :summary,
                       findings = CAST(:findings AS jsonb), model_name = :model, model_version = :version,
                       prompt_version = :prompt, completed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = :id AND result_status = 'PROCESSING' AND status = 'ACTIVE' AND deleted_at IS NULL
                """).param("id", request.id()).param("summary", result.get("summary").stringValue())
                .param("findings", result.get("findings").toString()).param("model", meta.get("model_name").stringValue())
                .param("version", meta.get("model_version").stringValue()).param("prompt", meta.get("prompt_version").intValue())
                .update();
        if (updated == 1) {
            db.sql("""
                    UPDATE contracts SET published_review_id = :review, processing_status = 'COMPLETED',
                           updated_at = CURRENT_TIMESTAMP WHERE id = :contract
                    """).param("review", request.id()).param("contract", source.contractId()).update();
            // Include the V6 question trigger and publication pointer in the same deadline.
            deadline.requireTimeRemaining(end, "REVIEW_TIMEOUT");
        }
    }

    private void fail(ReviewRequested request, String code) {
        log.warn("Contract review {} failed ({})", request.id(), code);
        try {
            transaction.executeWithoutResult(status -> {
                limitAttemptLockWait(request.extraction());
                boolean current = lockCurrent(request);
                if (markFailed(request.id(), code) == 1 && current) {
                    ContractAnalysisState.updateContract(db, request.extraction().contractId(), "FAILED");
                }
            });
        } catch (RuntimeException exception) {
            log.error("Could not store review failure for {} ({})", request.id(), exception.getClass().getSimpleName());
        }
    }

    private void limitAttemptLockWait(ExtractCompleted source) {
        long remaining = deadline.remaining(deadline.expiresAt(source.attemptId())).toMillis();
        deadline.limitLockWait(Math.max(ContractAnalysisDeadline.RECOVERY_LOCK_WAIT_MILLIS, remaining));
    }

    private int markFailed(UUID id, String code) {
        return db.sql("""
                UPDATE contract_reviews SET result_status = 'FAILED', error_code = :code,
                       completed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                WHERE id = :id AND result_status = 'PROCESSING' AND status = 'ACTIVE' AND deleted_at IS NULL
                """).param("code", code).param("id", id).update();
    }

    record ReviewRequested(UUID id, ExtractCompleted extraction) {}
}
