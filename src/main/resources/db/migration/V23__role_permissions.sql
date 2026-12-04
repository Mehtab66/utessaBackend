-- A practice's own page access per role. No row = the built-in default for that role.
CREATE TABLE org_role_permissions (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    role             VARCHAR(20) NOT NULL,
    permissions      JSONB NOT NULL DEFAULT '[]'::jsonb,
    updated_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_org_role_permissions UNIQUE (organization_id, role)
);
