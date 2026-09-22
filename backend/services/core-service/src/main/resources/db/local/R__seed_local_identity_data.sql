-- Local-only fixtures. This location is enabled only by application-local.yml.
INSERT INTO core.app_user (
    id,
    email,
    email_normalized,
    display_name,
    avatar_url,
    status,
    created_at,
    updated_at,
    row_version
)
VALUES
    (
        1001,
        'alice@concordia.local',
        'alice@concordia.local',
        'Alice Developer',
        NULL,
        'ACTIVE',
        TIMESTAMPTZ '2026-01-01 00:00:00+00',
        TIMESTAMPTZ '2026-01-01 00:00:00+00',
        0
    ),
    (
        1002,
        'disabled@concordia.local',
        'disabled@concordia.local',
        'Disabled Developer',
        NULL,
        'DISABLED',
        TIMESTAMPTZ '2026-01-01 00:00:00+00',
        TIMESTAMPTZ '2026-01-01 00:00:00+00',
        0
    )
ON CONFLICT (id) DO UPDATE SET
    email = EXCLUDED.email,
    email_normalized = EXCLUDED.email_normalized,
    display_name = EXCLUDED.display_name,
    avatar_url = EXCLUDED.avatar_url,
    status = EXCLUDED.status,
    updated_at = EXCLUDED.updated_at,
    row_version = EXCLUDED.row_version;

-- Both local users use the password DevPass123!; only its BCrypt hash is stored.
INSERT INTO core.user_credential (
    user_id,
    password_hash,
    password_changed_at,
    failed_attempts,
    locked_until,
    updated_at
)
VALUES
    (
        1001,
        '$2a$12$0ampkH8eXsPG6GjhWR1GOOLxxVy4z7nccpDFFqlcixsqHw5Uoxb3a',
        TIMESTAMPTZ '2026-01-01 00:00:00+00',
        0,
        NULL,
        TIMESTAMPTZ '2026-01-01 00:00:00+00'
    ),
    (
        1002,
        '$2a$12$0ampkH8eXsPG6GjhWR1GOOLxxVy4z7nccpDFFqlcixsqHw5Uoxb3a',
        TIMESTAMPTZ '2026-01-01 00:00:00+00',
        0,
        NULL,
        TIMESTAMPTZ '2026-01-01 00:00:00+00'
    )
ON CONFLICT (user_id) DO UPDATE SET
    password_hash = EXCLUDED.password_hash,
    password_changed_at = EXCLUDED.password_changed_at,
    failed_attempts = EXCLUDED.failed_attempts,
    locked_until = EXCLUDED.locked_until,
    updated_at = EXCLUDED.updated_at;

-- One expired and revoked session is useful for mapper and cleanup-query development.
INSERT INTO core.refresh_session (
    id,
    family_id,
    user_id,
    token_hash,
    device_id,
    parent_id,
    replaced_by_id,
    issued_at,
    expires_at,
    consumed_at,
    revoked_at,
    revoke_reason
)
VALUES (
    '10000000-0000-0000-0000-000000000001',
    '10000000-0000-0000-0000-000000000100',
    1001,
    decode('f60de8dc1f9d48aac009d97155f0dee94c46d0f0d1a4a686e2ab32cfe2310b6d', 'hex'),
    '10000000-0000-0000-0000-000000001000',
    NULL,
    NULL,
    TIMESTAMPTZ '2026-01-01 00:00:00+00',
    TIMESTAMPTZ '2026-01-08 00:00:00+00',
    NULL,
    TIMESTAMPTZ '2026-01-02 00:00:00+00',
    'LOGOUT'
)
ON CONFLICT (id) DO NOTHING;

SELECT setval(
    pg_get_serial_sequence('core.app_user', 'id'),
    (SELECT max(id) FROM core.app_user),
    true
);
