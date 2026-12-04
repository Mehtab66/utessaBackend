-- A practice's own role list. One row per built-in role the practice changed (name, description,
-- icon, order, hidden), and one row per role the practice added (builtin_role is null; its pages
-- live in permissions). Built-in roles keep their page settings in org_role_permissions.
CREATE TABLE org_roles (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    builtin_role     VARCHAR(20),
    name             VARCHAR(80),
    description      VARCHAR(300),
    icon             VARCHAR(30),
    sort_order       INT NOT NULL DEFAULT 0,
    hidden           BOOLEAN NOT NULL DEFAULT FALSE,
    permissions      JSONB NOT NULL DEFAULT '[]'::jsonb,
    updated_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_org_roles_builtin UNIQUE (organization_id, builtin_role)
);
CREATE INDEX idx_org_roles_org ON org_roles (organization_id);

-- A person (or invite) on a role the practice added. Their built-in role stays MEMBER underneath.
ALTER TABLE memberships ADD COLUMN custom_role_id UUID REFERENCES org_roles(id) ON DELETE SET NULL;
ALTER TABLE org_invitations ADD COLUMN custom_role_id UUID REFERENCES org_roles(id) ON DELETE SET NULL;
