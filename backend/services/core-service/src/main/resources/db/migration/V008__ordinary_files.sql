ALTER TABLE core.document_node DROP CONSTRAINT ck_document_node_type;
ALTER TABLE core.document_node ADD CONSTRAINT ck_document_node_type
    CHECK (type IN ('FOLDER', 'DOCUMENT', 'FILE'));
COMMENT ON COLUMN core.document_node.type IS 'FOLDER=目录；DOCUMENT=Yjs 协作文档；FILE=普通上传文件';

CREATE TABLE core.file_object (
    node_id BIGINT PRIMARY KEY REFERENCES core.document_node(id) ON DELETE CASCADE,
    object_key VARCHAR(160) NOT NULL UNIQUE,
    size_bytes BIGINT NOT NULL CHECK (size_bytes BETWEEN 0 AND 10485760),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_file_object_key CHECK (object_key ~ '^files/[1-9][0-9]*/[a-f0-9-]{36}$')
);
-- 同一个表承担未完成上传回收和删除重试；对象 key 永不复用，不依赖 MQ。
CREATE TABLE core.file_cleanup (
    object_key VARCHAR(160) PRIMARY KEY,
    available_at TIMESTAMPTZ NOT NULL,
    claimed BOOLEAN NOT NULL DEFAULT false,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error VARCHAR(120),
    CONSTRAINT ck_file_cleanup_key CHECK (object_key ~ '^files/[1-9][0-9]*/[a-f0-9-]{36}$')
);
CREATE INDEX ix_file_cleanup_available ON core.file_cleanup(available_at);
