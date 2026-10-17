CREATE SCHEMA IF NOT EXISTS collaboration;
CREATE TABLE IF NOT EXISTS collaboration.document_state (
    scope varchar(32) NOT NULL,
    document_id bigint NOT NULL CHECK (document_id > 0),
    archived_seq bigint NOT NULL DEFAULT 0 CHECK (archived_seq >= 0),
    snapshot bytea NOT NULL DEFAULT '\x0000',
    next_archive_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(scope, document_id)
);
CREATE INDEX IF NOT EXISTS document_archive_due_idx
    ON collaboration.document_state(scope, next_archive_at);
CREATE TABLE IF NOT EXISTS collaboration.document_update (
    scope varchar(32) NOT NULL,
    document_id bigint NOT NULL,
    server_seq bigint NOT NULL CHECK (server_seq > 0),
    client_instance_id uuid NOT NULL,
    client_seq bigint NOT NULL CHECK (client_seq > 0),
    payload bytea NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 1048576),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(scope, document_id, server_seq),
    UNIQUE(scope, document_id, client_instance_id, client_seq),
    FOREIGN KEY(scope, document_id) REFERENCES collaboration.document_state(scope, document_id)
);
