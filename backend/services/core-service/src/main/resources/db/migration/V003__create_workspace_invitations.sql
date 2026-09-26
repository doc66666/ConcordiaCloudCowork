CREATE TABLE core.workspace_invitation (
    id UUID NOT NULL,
    workspace_id BIGINT NOT NULL,
    invitee_user_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    invited_by BIGINT NOT NULL,
    expires_at TIMESTAMPTZ(3) NOT NULL,
    accepted_at TIMESTAMPTZ(3),
    created_at TIMESTAMPTZ(3) NOT NULL,
    updated_at TIMESTAMPTZ(3) NOT NULL,

    CONSTRAINT pk_workspace_invitation PRIMARY KEY (id),
    CONSTRAINT fk_workspace_invitation_workspace FOREIGN KEY (workspace_id)
        REFERENCES core.workspace (id),
    CONSTRAINT fk_workspace_invitation_invitee FOREIGN KEY (invitee_user_id)
        REFERENCES core.app_user (id),
    CONSTRAINT fk_workspace_invitation_invited_by FOREIGN KEY (invited_by)
        REFERENCES core.app_user (id),
    CONSTRAINT ck_workspace_invitation_role CHECK (role IN ('ADMIN', 'EDITOR', 'VIEWER')),
    CONSTRAINT ck_workspace_invitation_status
        CHECK (status IN ('PENDING', 'ACCEPTED', 'REVOKED', 'EXPIRED')),
    CONSTRAINT ck_workspace_invitation_expiry CHECK (expires_at > created_at),
    CONSTRAINT ck_workspace_invitation_time_order CHECK (updated_at >= created_at),
    CONSTRAINT ck_workspace_invitation_acceptance CHECK (
        (status = 'ACCEPTED' AND accepted_at IS NOT NULL)
        OR (status <> 'ACCEPTED' AND accepted_at IS NULL)
    )
);

CREATE UNIQUE INDEX uk_workspace_invitation_pending_invitee
    ON core.workspace_invitation (workspace_id, invitee_user_id)
    WHERE status = 'PENDING';

CREATE INDEX ix_workspace_invitation_workspace_status_expiry
    ON core.workspace_invitation (workspace_id, status, expires_at);
