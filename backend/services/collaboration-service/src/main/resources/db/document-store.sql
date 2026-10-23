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

-- 幂等升级现有归档库；启动时持有 DocumentArchiveConfig 的 advisory lock。
ALTER TABLE collaboration.document_state ADD COLUMN IF NOT EXISTS deleted boolean NOT NULL DEFAULT false;
ALTER TABLE collaboration.document_state ADD COLUMN IF NOT EXISTS cleanup_completed boolean NOT NULL DEFAULT false;
CREATE INDEX IF NOT EXISTS document_cleanup_pending_idx
    ON collaboration.document_state(scope,next_archive_at) WHERE deleted AND NOT cleanup_completed;

ALTER TABLE collaboration.document_state ADD COLUMN IF NOT EXISTS recovery_id varchar(36) NOT NULL DEFAULT '0';
-- A durable, bounded recovery job; terminal rows also form the future ChatService notification outbox.
CREATE TABLE IF NOT EXISTS collaboration.document_recovery (
    scope varchar(32) NOT NULL,
    document_id bigint NOT NULL,
    base_recovery_id varchar(36) NOT NULL,
    recovery_id uuid NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'PENDING',
    attempts integer NOT NULL DEFAULT 0,
    reason varchar(256) NOT NULL,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    notification_pending boolean NOT NULL DEFAULT false,
    PRIMARY KEY(scope, document_id, base_recovery_id),
    UNIQUE(scope, recovery_id),
    CHECK(status IN ('PENDING','REBUILDING','RESOLVED','DEGRADED','FAILED','CANCELLED')),
    FOREIGN KEY(scope,document_id) REFERENCES collaboration.document_state(scope,document_id)
);
CREATE INDEX IF NOT EXISTS document_recovery_due_idx ON collaboration.document_recovery(scope,next_attempt_at)
    WHERE status IN ('PENDING','REBUILDING');
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS baseline_seq bigint;
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS baseline_snapshot bytea;

-- 升级时必须停止所有旧版 collaboration 实例：旧代码把 archived_seq 当作快照水位。
-- archived_seq 保留为“增量已持久化”水位；snapshot_seq 是快照实际覆盖的水位。
-- 先添加可空字段，只回填 NULL，最后收紧约束；中途重启可继续，不覆盖已升级后的快照水位。
ALTER TABLE collaboration.document_state ADD COLUMN IF NOT EXISTS snapshot_seq bigint
    CHECK (snapshot_seq >= 0 AND snapshot_seq <= archived_seq);
UPDATE collaboration.document_state SET snapshot_seq=archived_seq WHERE snapshot_seq IS NULL;
ALTER TABLE collaboration.document_state ALTER COLUMN snapshot_seq SET DEFAULT 0;
ALTER TABLE collaboration.document_state ALTER COLUMN snapshot_seq SET NOT NULL;
ALTER TABLE collaboration.document_state ADD COLUMN IF NOT EXISTS next_snapshot_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX IF NOT EXISTS document_snapshot_due_idx
    ON collaboration.document_state(scope,next_snapshot_at) WHERE NOT deleted;
-- 恢复结果投递与正文恢复分开重试；跨节点以租约和 claim token 防止旧任务覆盖新结果。
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS notification_attempts integer NOT NULL DEFAULT 0;
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS notification_next_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS notification_claim uuid;
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS notification_locked_until timestamptz;
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS notification_error varchar(128);
ALTER TABLE collaboration.document_recovery ADD COLUMN IF NOT EXISTS notification_handed_off_at timestamptz;
CREATE INDEX IF NOT EXISTS document_recovery_notification_idx
    ON collaboration.document_recovery(scope,notification_next_at) WHERE notification_pending;
