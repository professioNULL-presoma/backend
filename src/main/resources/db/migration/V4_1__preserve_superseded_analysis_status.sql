ALTER TABLE ocr_results ADD COLUMN superseded_analysis_status VARCHAR(30)
    CHECK (superseded_analysis_status IN ('FAILED', 'RETAKE_REQUIRED'));

-- Before a retry, the contract can only be FAILED or RETAKE_REQUIRED.
-- OCR may have completed successfully before extraction or review failed.
UPDATE ocr_results previous
SET superseded_analysis_status = CASE WHEN previous.processing_status = 'RETAKE_REQUIRED'
                                     THEN 'RETAKE_REQUIRED' ELSE 'FAILED' END
WHERE EXISTS (SELECT 1 FROM ocr_results retry
              WHERE retry.parent_ocr_result_id = previous.id AND retry.contract_id = previous.contract_id);
