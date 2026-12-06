package com.professionull.presoma.contracts;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

final class ContractAnalysisState {
    private ContractAnalysisState() {}

    static boolean lockCurrent(JdbcClient db, UUID contractId, UUID attemptId, String expectedStatus) {
        // Retakes also lock the contract first. Read the latest attempt only after acquiring that lock.
        boolean currentStatus = db.sql("""
                SELECT processing_status FROM contracts
                WHERE id = :id AND deleted_at IS NULL AND status IN ('ACTIVE', 'PRIVATE')
                FOR UPDATE
                """).param("id", contractId).query(String.class).optional()
                .filter(expectedStatus::equals).isPresent();
        return currentStatus && db.sql("""
                SELECT id FROM ocr_results
                WHERE contract_id = :id AND deleted_at IS NULL AND status = 'ACTIVE'
                ORDER BY attempt_no DESC LIMIT 1
                """).param("id", contractId).query(UUID.class).optional()
                .filter(attemptId::equals).isPresent();
    }

    static void updateContract(JdbcClient db, UUID contractId, String status) {
        db.sql("""
                UPDATE contracts SET processing_status = :status, updated_at = CURRENT_TIMESTAMP WHERE id = :id
                """).param("status", status).param("id", contractId).update();
    }
}
