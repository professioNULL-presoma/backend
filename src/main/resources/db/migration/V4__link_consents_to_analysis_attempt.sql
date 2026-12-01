ALTER TABLE user_consents
    ADD COLUMN ocr_result_id UUID,
    ADD CONSTRAINT user_consents_attempt_contract_required CHECK (
        ocr_result_id IS NULL OR contract_id IS NOT NULL
    ),
    ADD CONSTRAINT user_consents_attempt_fk FOREIGN KEY (contract_id, ocr_result_id)
        REFERENCES ocr_results (contract_id, id);
