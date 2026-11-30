ALTER TABLE core.workspace_invitation DROP CONSTRAINT ck_workspace_invitation_status;
ALTER TABLE core.workspace_invitation ADD CONSTRAINT ck_workspace_invitation_status
    CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'REVOKED', 'EXPIRED'));

CREATE TABLE core.chat_delivery (
    event_id UUID PRIMARY KEY,
    payload TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'PROCESSING', 'DELIVERED', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    claim_token UUID,
    locked_until TIMESTAMPTZ,
    last_error VARCHAR(240),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    delivered_at TIMESTAMPTZ,
    CHECK ((status = 'PROCESSING') = (claim_token IS NOT NULL AND locked_until IS NOT NULL))
);
CREATE INDEX ix_chat_delivery_ready ON core.chat_delivery (next_attempt_at, created_at)
    WHERE status IN ('PENDING', 'PROCESSING');
