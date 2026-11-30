CREATE TABLE chat_conversation (
    id UUID PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('DIRECT', 'WORKSPACE')),
    user_low BIGINT,
    user_high BIGINT,
    workspace_id BIGINT UNIQUE,
    last_seq BIGINT NOT NULL DEFAULT 0 CHECK (last_seq >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_low, user_high),
    CHECK ((kind = 'DIRECT' AND user_low IS NOT NULL AND user_high IS NOT NULL
            AND user_low > 0 AND user_high > user_low AND workspace_id IS NULL)
        OR (kind = 'WORKSPACE' AND workspace_id IS NOT NULL AND workspace_id > 0
            AND user_low IS NULL AND user_high IS NULL))
);
CREATE INDEX ix_chat_direct_low ON chat_conversation(user_low, updated_at DESC);
CREATE INDEX ix_chat_direct_high ON chat_conversation(user_high, updated_at DESC);

CREATE TABLE chat_message (
    conversation_id UUID NOT NULL REFERENCES chat_conversation(id),
    seq BIGINT NOT NULL CHECK (seq > 0),
    sender_id BIGINT NOT NULL CHECK (sender_id > 0),
    client_message_id UUID NOT NULL,
    body JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (conversation_id, seq),
    UNIQUE (conversation_id, sender_id, client_message_id)
);

CREATE TABLE chat_event_inbox (
    event_id UUID PRIMARY KEY,
    payload_hash BYTEA NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
