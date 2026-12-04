-- Team access: invitations, a login link on staff/provider records, and an access history log.

CREATE TABLE org_invitations (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    email            VARCHAR(255) NOT NULL,
    full_name        VARCHAR(200),
    role             VARCHAR(20) NOT NULL,
    staff_member_id  UUID REFERENCES staff_members(id) ON DELETE SET NULL,
    token_hash       VARCHAR(64) NOT NULL UNIQUE,
    invited_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    expires_at       TIMESTAMPTZ NOT NULL,
    accepted_at      TIMESTAMPTZ,
    cancelled_at     TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- One open invite per email per practice
CREATE UNIQUE INDEX uq_org_invitation_open
    ON org_invitations (organization_id, LOWER(email))
    WHERE accepted_at IS NULL AND cancelled_at IS NULL;

CREATE INDEX idx_org_invitations_org ON org_invitations (organization_id);

-- Which login belongs to a staff or provider record (at most one record per login per practice)
ALTER TABLE staff_members ADD COLUMN user_id UUID REFERENCES users(id) ON DELETE SET NULL;
CREATE UNIQUE INDEX uq_staff_members_user ON staff_members (organization_id, user_id) WHERE user_id IS NOT NULL;

-- Who invited, changed or removed whom, and when
CREATE TABLE access_audit (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    actor_user_id    UUID,
    actor_name       VARCHAR(200),
    subject_user_id  UUID,
    subject_email    VARCHAR(255),
    action           VARCHAR(40) NOT NULL,
    detail           TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_access_audit_org ON access_audit (organization_id, created_at DESC);
