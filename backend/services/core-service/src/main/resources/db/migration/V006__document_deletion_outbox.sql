-- 文档删除同样是访问失效事件，复用现有投递租约和重试，不新增发送器。
ALTER TABLE core.permission_event_outbox
    ADD COLUMN document_id bigint,
    ALTER COLUMN user_id DROP NOT NULL,
    ALTER COLUMN workspace_permission_version DROP NOT NULL,
    DROP CONSTRAINT ck_permission_event_type,
    DROP CONSTRAINT ck_permission_event_ids;
ALTER TABLE core.permission_event_outbox ADD CONSTRAINT ck_permission_event_type CHECK (
    event_type IN ('WORKSPACE_MEMBER_REMOVED','WORKSPACE_MEMBER_ROLE_CHANGED','DOCUMENT_DELETED'));
ALTER TABLE core.permission_event_outbox ADD CONSTRAINT ck_permission_event_ids CHECK (
    workspace_id > 0 AND (
        (event_type = 'DOCUMENT_DELETED' AND document_id IS NOT NULL AND document_id > 0
            AND user_id IS NULL AND workspace_permission_version IS NULL)
        OR (event_type <> 'DOCUMENT_DELETED' AND document_id IS NULL
            AND user_id IS NOT NULL AND user_id > 0
            AND workspace_permission_version IS NOT NULL AND workspace_permission_version > 0)));
CREATE UNIQUE INDEX uk_document_deleted_event ON core.permission_event_outbox(document_id)
    WHERE event_type = 'DOCUMENT_DELETED';
