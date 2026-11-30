-- One stable row serializes refresh rotation and logout across all token generations.
CREATE TABLE core.login_session (
    id uuid PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES core.app_user(id),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz
);
INSERT INTO core.login_session(id, user_id, expires_at, revoked_at)
SELECT family_id, min(user_id), max(expires_at), min(revoked_at)
FROM core.refresh_session GROUP BY family_id;
ALTER TABLE core.refresh_session ADD CONSTRAINT fk_refresh_login_session
    FOREIGN KEY (family_id) REFERENCES core.login_session(id);

ALTER TABLE core.permission_event_outbox
    ADD COLUMN session_id uuid,
    ALTER COLUMN workspace_id DROP NOT NULL,
    DROP CONSTRAINT ck_permission_event_type,
    DROP CONSTRAINT ck_permission_event_ids;
ALTER TABLE core.permission_event_outbox ADD CONSTRAINT ck_permission_event_type CHECK (
    event_type IN ('WORKSPACE_MEMBER_REMOVED','WORKSPACE_MEMBER_ROLE_CHANGED','DOCUMENT_DELETED',
                  'WORKSPACE_ARCHIVED','LOGIN_SESSION_REVOKED'));
ALTER TABLE core.permission_event_outbox ADD CONSTRAINT ck_permission_event_ids CHECK (
    (event_type = 'LOGIN_SESSION_REVOKED' AND session_id IS NOT NULL
        AND user_id IS NOT NULL AND user_id > 0 AND workspace_id IS NULL
        AND document_id IS NULL AND workspace_permission_version IS NULL)
    OR (session_id IS NULL AND workspace_id IS NOT NULL AND workspace_id > 0 AND (
        (event_type = 'DOCUMENT_DELETED' AND document_id IS NOT NULL AND document_id > 0
            AND user_id IS NULL AND workspace_permission_version IS NULL)
        OR (event_type = 'WORKSPACE_ARCHIVED' AND user_id IS NULL AND document_id IS NULL
            AND workspace_permission_version IS NOT NULL AND workspace_permission_version > 0)
        OR (event_type IN ('WORKSPACE_MEMBER_REMOVED','WORKSPACE_MEMBER_ROLE_CHANGED') AND document_id IS NULL
            AND user_id IS NOT NULL AND user_id > 0
            AND workspace_permission_version IS NOT NULL AND workspace_permission_version > 0))));
CREATE UNIQUE INDEX uk_login_session_revocation ON core.permission_event_outbox(session_id)
    WHERE event_type = 'LOGIN_SESSION_REVOKED';
