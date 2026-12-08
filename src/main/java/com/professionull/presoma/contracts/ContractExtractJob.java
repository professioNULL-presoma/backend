package com.professionull.presoma.contracts;

import com.professionull.presoma.contracts.ContractOcrJob.OcrCompleted;
import com.professionull.presoma.contracts.FastApiClient.Failure;
import java.time.Instant;
import java.util.Optional;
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
import tools.jackson.databind.JsonNode;

final class ContractExtractJob {
    private static final Logger log = LoggerFactory.getLogger(ContractExtractJob.class);
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final Executor executor;
    private final FastApiExtractClient client;
    private final ContractAnalysisDeadline deadline;
    private final ApplicationEventPublisher events;
    private final boolean reviewEnabled;

    ContractExtractJob(JdbcClient db, PlatformTransactionManager transactions, Executor executor,
                       FastApiExtractClient client, ContractAnalysisDeadline deadline, ApplicationEventPublisher events,
                       boolean reviewEnabled) {
        this.db = db;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.executor = executor;
        this.client = client;
        this.deadline = deadline;
        this.events = events;
        this.reviewEnabled = reviewEnabled;
    }

    @TransactionalEventListener
    public void afterOcr(OcrCompleted request) {
        try {
            executor.execute(() -> claim(request).ifPresent(extraction -> process(request, extraction)));
        } catch (RejectedExecutionException exception) {
            claim(request).ifPresent(extraction -> fail(request, extraction.id(), "EXTRACT_QUEUE_FULL"));
        }
    }

    private Optional<Extraction> claim(OcrCompleted request) {
        try {
            return transaction.execute(status -> {
                if (!lockCurrent(request)) {
                    return Optional.empty();
                }
                return db.sql("""
                        WITH source AS (
                            SELECT id, contract_id, pages FROM ocr_results
                            WHERE id = :attemptId AND contract_id = :contractId
                              AND processing_status = 'COMPLETED'
                              AND retake_pages = '[]'::jsonb
                              AND jsonb_typeof(pages) = 'array' AND pages <> '[]'::jsonb
                        ), claimed AS (
                            INSERT INTO contract_details (contract_id, ocr_result_id, revision_no, extraction_status)
                            SELECT contract_id, id, 1, 'PROCESSING' FROM source
                            ON CONFLICT (ocr_result_id, revision_no) DO NOTHING
                            RETURNING id, ocr_result_id
                        )
                        SELECT claimed.id, source.pages::text AS pages
                        FROM claimed JOIN source ON source.id = claimed.ocr_result_id
                        """).param("attemptId", request.attemptId()).param("contractId", request.contractId())
                        .query((row, index) -> new Extraction(row.getObject("id", UUID.class), row.getString("pages")))
                        .optional();
            });
        } catch (RuntimeException exception) {
            log.error("Could not start extraction for OCR attempt {} ({})",
                    request.attemptId(), exception.getClass().getSimpleName());
            transaction.executeWithoutResult(status -> {
                if (lockCurrent(request)) {
                    db.sql("""
                            UPDATE contracts SET processing_status = 'FAILED', updated_at = CURRENT_TIMESTAMP
                            WHERE id = :contract AND NOT EXISTS (SELECT 1 FROM contract_details
                                WHERE ocr_result_id = :attempt AND revision_no = 1)
                            """).param("contract", request.contractId()).param("attempt", request.attemptId()).update();
                }
            });
            return Optional.empty();
        }
    }

    private void process(OcrCompleted request, Extraction extraction) {
        try {
            complete(request, extraction, client.extract(extraction.pages(), deadline.expiresAt(request.attemptId())));
        } catch (Failure exception) {
            fail(request, extraction.id(), exception.getMessage());
        } catch (RuntimeException exception) {
            fail(request, extraction.id(), "EXTRACT_INTERNAL_ERROR");
        }
    }

    private void complete(OcrCompleted request, Extraction extraction, JsonNode result) {
        transaction.executeWithoutResult(status -> {
            Instant end = deadline.expiresAt(request.attemptId());
            deadline.limitLockWait(deadline.requireTimeRemaining(end, "EXTRACT_TIMEOUT"));
            if (!ContractAnalysisState.lockCurrent(db, request.contractId(), request.attemptId(), "EXTRACTING")) {
                return;
            }
            deadline.limitLockWait(deadline.requireTimeRemaining(end, "EXTRACT_TIMEOUT"));
            boolean processing = db.sql("""
                    SELECT id FROM contract_details WHERE id = :id AND ocr_result_id = :attempt
                      AND extraction_status = 'PROCESSING' AND status = 'ACTIVE' AND deleted_at IS NULL FOR UPDATE
                    """).param("id", extraction.id()).param("attempt", request.attemptId()).query(UUID.class).optional().isPresent();
            if (!processing) {
                return;
            }
            deadline.requireTimeRemaining(end, "EXTRACT_TIMEOUT");
            int updated = db.sql("""
                    UPDATE contract_details d SET
                        extraction_status = 'COMPLETED', updated_at = CURRENT_TIMESTAMP,
                        extraction_version = (ai.meta ->> 'extraction_version')::integer,
                        lease_type = ai.lease_type, contract_kind = ai.contract_kind,
                        property_type = ai.property_type, property_address_masked = ai.property_address_masked,
                        deposit_amount = ai.deposit_amount, deposit_schedule = ai.deposit_schedule,
                        monthly_rent_amount = ai.monthly_rent_amount, rent_payment_day = ai.rent_payment_day,
                        maintenance_fee_amount = ai.maintenance_fee_amount,
                        maintenance_fee_details = ai.maintenance_fee_details,
                        contract_signed_date = ai.contract_signed_date, handover_date = ai.handover_date,
                        lease_start_date = ai.lease_start_date, lease_end_date = ai.lease_end_date,
                        special_terms = ai.special_terms, field_evidence = ai.evidence
                    FROM jsonb_to_record(CAST(:result AS jsonb)) AS ai(
                        meta JSONB, lease_type TEXT, contract_kind TEXT, property_type TEXT,
                        property_address_masked TEXT, deposit_amount BIGINT, deposit_schedule JSONB,
                        monthly_rent_amount BIGINT, rent_payment_day INTEGER, maintenance_fee_amount BIGINT,
                        maintenance_fee_details JSONB, contract_signed_date DATE, handover_date DATE,
                        lease_start_date DATE, lease_end_date DATE, special_terms JSONB, evidence JSONB
                    )
                    WHERE d.id = :id AND d.extraction_status = 'PROCESSING'
                      AND d.status = 'ACTIVE' AND d.deleted_at IS NULL
                    """).param("id", extraction.id()).param("result", result.toString()).update();
            if (updated == 1 && reviewEnabled) {
                // Persist the handoff so a crash before the after-commit listener remains recoverable.
                ContractAnalysisState.updateContract(db, request.contractId(), "REVIEWING");
                events.publishEvent(new ExtractCompleted(request.contractId(), request.attemptId(),
                        extraction.id(), extraction.pages(), result));
            }
            deadline.requireTimeRemaining(end, "EXTRACT_TIMEOUT");
        });
    }

    private void fail(OcrCompleted request, UUID id, String code) {
        log.warn("Extraction for OCR attempt {} failed ({})", request.attemptId(), code);
        try {
            transaction.executeWithoutResult(status -> {
                // Before expiry, allow the remaining budget to persist an ordinary upstream failure.
                long remaining = deadline.remaining(deadline.expiresAt(request.attemptId())).toMillis();
                deadline.limitLockWait(Math.max(ContractAnalysisDeadline.RECOVERY_LOCK_WAIT_MILLIS, remaining));
                if (!lockCurrent(request)) {
                    return;
                }
                int updated = db.sql("""
                        UPDATE contract_details SET extraction_status = 'FAILED', updated_at = CURRENT_TIMESTAMP
                        WHERE id = :id AND extraction_status = 'PROCESSING'
                          AND status = 'ACTIVE' AND deleted_at IS NULL
                        """).param("id", id).update();
                if (updated == 1) {
                    ContractAnalysisState.updateContract(db, request.contractId(), "FAILED");
                }
            });
        } catch (RuntimeException exception) {
            log.error("Could not store extraction failure for OCR attempt {} ({})",
                    request.attemptId(), exception.getClass().getSimpleName());
        }
    }

    private boolean lockCurrent(OcrCompleted request) {
        return deadline.lockOpen(request.contractId(), request.attemptId(), "EXTRACTING");
    }

    record ExtractCompleted(UUID contractId, UUID attemptId, UUID detailId, String pages, JsonNode contract) {}

    private record Extraction(UUID id, String pages) {}
}
