package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.FastApiClient.Failure;
import com.professionull.presoma.contracts.ContractUploadService.OcrRequested;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

final class ContractOcrJob {
    private static final Logger log = LoggerFactory.getLogger(ContractOcrJob.class);
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final Executor executor;
    private final FastApiOcrClient client;
    private final String bucket;
    private final ContractAnalysisDeadline deadline;
    private final ApplicationEventPublisher events;

    ContractOcrJob(JdbcClient db, PlatformTransactionManager transactions, Executor executor,
                   FastApiOcrClient client, String bucket, ApplicationEventPublisher events, ContractAnalysisDeadline deadline) {
        this.db = db;
        this.transaction = new TransactionTemplate(transactions);
        // Queue rejection is handled on the registration thread after the intake transaction committed.
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.executor = executor;
        this.client = client;
        this.bucket = bucket;
        this.deadline = deadline;
        this.events = events;
    }

    @TransactionalEventListener
    public void afterRegistration(OcrRequested request) {
        if (request.fileCount() > 1) {
            fail(request, "PENDING", "OCR_MULTIPLE_FILES_UNSUPPORTED");
            return;
        }
        try {
            executor.execute(() -> process(request));
        } catch (RejectedExecutionException exception) {
            fail(request, "PENDING", "OCR_QUEUE_FULL");
        }
    }

    private void process(OcrRequested request) {
        try {
            if (!claim(request)) {
                return;
            }
        } catch (RuntimeException exception) {
            fail(request, "PENDING", "OCR_INTERNAL_ERROR");
            return;
        }

        try {
            var source = db.sql("""
                    SELECT f.object_key, u.storage_bucket
                    FROM contract_files f JOIN uploads u ON u.id = f.upload_id
                    WHERE f.contract_id = :contractId AND f.ocr_result_id = :attemptId
                      AND f.upload_order = 1 AND f.status = 'ACTIVE' AND f.deleted_at IS NULL
                    """).param("contractId", request.contractId()).param("attemptId", request.attemptId())
                    .query((row, index) -> new Source(row.getString("object_key"), row.getString("storage_bucket")))
                    .optional().orElseThrow(() -> new Failure("OCR_FILE_MISSING"));
            if (!bucket.equals(source.bucket())) {
                throw new Failure("OCR_BUCKET_MISMATCH");
            }
            finish(request, "PROCESSING", client.readWithRetry(source.key(), deadline.expiresAt(request.attemptId())), null);
        } catch (Failure exception) {
            fail(request, "PROCESSING", exception.getMessage());
        } catch (RuntimeException exception) {
            fail(request, "PROCESSING", "OCR_INTERNAL_ERROR");
        }
    }

    private boolean claim(OcrRequested request) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            if (!deadline.lockOpen(request.contractId(), request.attemptId(), "UPLOADED")) {
                return false;
            }
            int claimed = db.sql("""
                    UPDATE ocr_results
                    SET processing_status = 'PROCESSING', started_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                    WHERE id = :id AND processing_status = 'PENDING'
                    """).param("id", request.attemptId()).update();
            if (claimed == 1) {
                ContractAnalysisState.updateContract(db, request.contractId(), "OCR_PROCESSING");
            }
            return claimed == 1;
        }));
    }

    private void fail(OcrRequested request, String expected, String code) {
        log.warn("OCR attempt {} failed ({})", request.attemptId(), code);
        try {
            finish(request, expected, null, code);
        } catch (RuntimeException exception) {
            log.error("Could not store OCR failure for attempt {} ({})",
                    request.attemptId(), exception.getClass().getSimpleName());
        }
    }

    private void finish(OcrRequested request, String expected, FastApiOcrClient.Result result, String error) {
        boolean failed = result == null;
        boolean retake = !failed && !result.retakePages().isEmpty();
        String attemptStatus = failed ? "FAILED" : retake ? "RETAKE_REQUIRED" : "COMPLETED";
        String contractStatus = failed ? "FAILED" : retake ? "RETAKE_REQUIRED" : "EXTRACTING";
        String expectedContract = "PENDING".equals(expected) ? "UPLOADED" : "OCR_PROCESSING";
        transaction.executeWithoutResult(status -> {
            if (!deadline.lockOpen(request.contractId(), request.attemptId(), expectedContract)) {
                return;
            }
            int updated = db.sql("""
                    UPDATE ocr_results
                    SET processing_status = :status, pages = CAST(:pages AS jsonb),
                        retake_pages = CAST(:retake AS jsonb), error_code = :error,
                        completed_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                    WHERE id = :id AND processing_status = :expected
                    """).param("status", attemptStatus).param("pages", failed ? null : result.pages().toString())
                    .param("retake", failed ? "[]" : result.retakePages().toString()).param("error", error)
                    .param("id", request.attemptId()).param("expected", expected).update();
            if (updated == 1) {
                ContractAnalysisState.updateContract(db, request.contractId(), contractStatus);
                if (!failed && !retake) {
                    events.publishEvent(new OcrCompleted(request.contractId(), request.attemptId()));
                }
            }
        });
    }

    record OcrCompleted(UUID contractId, UUID attemptId) {}

    private record Source(String key, String bucket) {}
}
