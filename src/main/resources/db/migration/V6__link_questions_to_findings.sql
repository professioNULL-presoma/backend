ALTER TABLE contract_questions ADD COLUMN finding_id TEXT
    CHECK (finding_id IS NULL OR (source = 'AI' AND btrim(finding_id) <> ''));

-- Older rows may lack enough information to identify a single finding.
WITH matches AS (
    SELECT q.id, min(f->>'id') AS finding_id
    FROM contract_questions q
    JOIN contract_reviews r ON r.id = q.contract_review_id
    CROSS JOIN LATERAL jsonb_array_elements(r.findings) AS f
    WHERE q.source = 'AI' AND q.question_text = f->>'question'
      AND (q.field IS NULL OR q.field = f->>'topic') AND btrim(f->>'id') <> ''
    GROUP BY q.id HAVING count(*) = 1
)
UPDATE contract_questions q SET finding_id = m.finding_id
FROM matches m WHERE q.id = m.id;

-- The review writer persists the AI response as a snapshot. Create its question
-- rows in the same transaction, taking the id directly from each finding.
CREATE FUNCTION create_review_finding_questions() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO contract_questions
        (contract_id, contract_review_id, source, finding_id, field, question_text, evidence, display_order)
    SELECT NEW.contract_id, NEW.id, 'AI', f->>'id', f->>'topic', f->>'question',
           f->'evidence'->0->>'quote', position
    FROM jsonb_array_elements(NEW.findings) WITH ORDINALITY AS findings(f, position)
    WHERE btrim(f->>'question') <> '' AND btrim(f->>'id') <> '';
    RETURN NEW;
END;
$$;

CREATE TRIGGER create_questions_on_completed_review
AFTER INSERT ON contract_reviews FOR EACH ROW
WHEN (NEW.result_status = 'COMPLETED' AND NEW.findings IS NOT NULL)
EXECUTE FUNCTION create_review_finding_questions();

CREATE TRIGGER create_questions_on_review_completion
AFTER UPDATE ON contract_reviews FOR EACH ROW
WHEN ((OLD.result_status <> 'COMPLETED' OR OLD.findings IS NULL)
      AND NEW.result_status = 'COMPLETED' AND NEW.findings IS NOT NULL)
EXECUTE FUNCTION create_review_finding_questions();
