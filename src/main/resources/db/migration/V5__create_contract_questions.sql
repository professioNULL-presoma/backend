CREATE TABLE contract_questions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    contract_id UUID NOT NULL REFERENCES contracts (id),
    contract_review_id UUID,
    source VARCHAR(10) NOT NULL CHECK (source IN ('USER', 'AI')),
    field VARCHAR(50),
    question_text TEXT NOT NULL CHECK (length(trim(question_text)) > 0),
    evidence TEXT,
    display_order INTEGER NOT NULL CHECK (display_order > 0),
    status VARCHAR(30) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DELETED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    FOREIGN KEY (contract_id, contract_review_id) REFERENCES contract_reviews (contract_id, id),
    CHECK ((source = 'AI') = (contract_review_id IS NOT NULL))
);

CREATE UNIQUE INDEX contract_questions_user_order ON contract_questions (contract_id, display_order)
    WHERE source = 'USER';
CREATE UNIQUE INDEX contract_questions_ai_order ON contract_questions (contract_review_id, display_order)
    WHERE source = 'AI';
