-- Ordinary FILE editing coordination only. Yjs DOCUMENT uses its own realtime append path.
-- All acquire/renew/release/publish operations first lock the same document_node row.
CREATE TABLE core.file_edit_lease (
    token UUID PRIMARY KEY,
    node_id BIGINT NOT NULL REFERENCES core.document_node(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES core.app_user(id) ON DELETE CASCADE,
    client_id UUID NOT NULL,
    mode VARCHAR(8) NOT NULL CHECK (mode IN ('HUMAN', 'AGENT')),
    expires_at TIMESTAMPTZ NOT NULL,
    UNIQUE (node_id, user_id, client_id, mode)
);
CREATE INDEX ix_file_edit_lease_node_expiry ON core.file_edit_lease(node_id, expires_at);
COMMENT ON TABLE core.file_edit_lease IS '短期人工编辑许可/Agent独占租约；PG节点行锁与最终发布共用一个原子边界';
