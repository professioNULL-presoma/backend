-- Run with psql -v ON_ERROR_STOP=1 after applying V1 and V2 to a test database.
BEGIN;

DO $$
DECLARE
    member_id UUID;
    test_contract_id UUID;
    ocr_id UUID;
    detail_id UUID;
    review_id UUID;
    failed_constraint TEXT;
BEGIN
    INSERT INTO users (email, password_hash, nickname)
    VALUES (gen_random_uuid()::text || '@example.test', 'test-hash', 'test')
    RETURNING id INTO member_id;

    INSERT INTO contracts (user_id) VALUES (member_id) RETURNING id INTO test_contract_id;
    INSERT INTO ocr_results (contract_id, attempt_no)
    VALUES (test_contract_id, 1) RETURNING id INTO ocr_id;
    INSERT INTO contract_details (contract_id, ocr_result_id, revision_no)
    VALUES (test_contract_id, ocr_id, 1) RETURNING id INTO detail_id;

    BEGIN
        INSERT INTO contract_reviews (contract_id, contract_detail_id, revision_no, result_status)
        VALUES (test_contract_id, detail_id, 1, 'COMPLETED');
        RAISE EXCEPTION 'Expected a completed review without completed_at to be rejected';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
        IF failed_constraint IS DISTINCT FROM 'contract_reviews_completed_at_required' THEN
            RAISE;
        END IF;
    END;

    INSERT INTO contract_reviews (contract_id, contract_detail_id, revision_no, result_status)
    VALUES (test_contract_id, detail_id, 1, 'PENDING') RETURNING id INTO review_id;

    BEGIN
        UPDATE contract_reviews SET result_status = 'COMPLETED' WHERE id = review_id;
        RAISE EXCEPTION 'Expected completion without completed_at to be rejected';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
        IF failed_constraint IS DISTINCT FROM 'contract_reviews_completed_at_required' THEN
            RAISE;
        END IF;
    END;

    UPDATE contract_reviews
    SET result_status = 'COMPLETED', completed_at = CURRENT_TIMESTAMP
    WHERE id = review_id;

    UPDATE contracts SET published_review_id = review_id WHERE id = test_contract_id;
END $$;

ROLLBACK;
