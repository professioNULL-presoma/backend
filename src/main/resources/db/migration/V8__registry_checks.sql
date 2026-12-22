CREATE TABLE registry_checks (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    upload_id UUID NOT NULL UNIQUE REFERENCES uploads(id),
    input_hash CHAR(64) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    status VARCHAR(16) NOT NULL CHECK (status IN ('PROCESSING','COMPLETED','FAILED')),
    result TEXT,
    CHECK ((status = 'COMPLETED' AND result IS NOT NULL) OR (status <> 'COMPLETED' AND result IS NULL))
);
CREATE INDEX registry_checks_owner ON registry_checks(user_id, created_at DESC, id DESC);
