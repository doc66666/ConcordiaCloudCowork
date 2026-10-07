-- Outbox rows commit atomically with business changes. No dispatcher is enabled yet.
CREATE TABLE core.permission_event_outbox (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(48) NOT NULL,
    workspace_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    workspace_permission_version BIGINT NOT NULL,
    created_at TIMESTAMPTZ(3) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    published_at TIMESTAMPTZ(3),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ(3) NOT NULL,
    claim_token UUID,
    locked_until TIMESTAMPTZ(3),
    CONSTRAINT ck_permission_event_type CHECK (event_type IN ('WORKSPACE_MEMBER_REMOVED', 'WORKSPACE_MEMBER_ROLE_CHANGED')),
    CONSTRAINT ck_permission_event_ids CHECK (workspace_id > 0 AND user_id > 0 AND workspace_permission_version > 0),
    CONSTRAINT ck_permission_event_status CHECK (status IN ('PENDING', 'PROCESSING', 'PUBLISHED')),
    CONSTRAINT ck_permission_event_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_permission_event_publication CHECK ((status = 'PUBLISHED') = (published_at IS NOT NULL)),
    CONSTRAINT ck_permission_event_claim CHECK (
        (status = 'PROCESSING' AND claim_token IS NOT NULL AND locked_until IS NOT NULL)
        OR (status <> 'PROCESSING' AND claim_token IS NULL AND locked_until IS NULL)
    ),
    CONSTRAINT uk_permission_event_version UNIQUE (workspace_id, workspace_permission_version, user_id, event_type)
);
-- No business foreign keys: deleting a subject must not delete its undelivered event.
CREATE INDEX ix_permission_event_pending
    ON core.permission_event_outbox (next_attempt_at, created_at, event_id) WHERE status = 'PENDING';
CREATE INDEX ix_permission_event_expired_claim
    ON core.permission_event_outbox (locked_until, event_id) WHERE status = 'PROCESSING';
