-- People invited to a project by email who are not in the practice yet.
-- When they accept the practice invite, they are added to the project with this role.
CREATE TABLE pm_project_invites (
    id                  UUID PRIMARY KEY,
    organization_id     UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id          UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    email               VARCHAR(255) NOT NULL,
    role                VARCHAR(10) NOT NULL DEFAULT 'MEMBER',
    invited_by_user_id  UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_project_invites_role CHECK (role IN ('LEAD', 'EDITOR', 'MEMBER', 'VIEWER'))
);
CREATE UNIQUE INDEX ux_pm_project_invites ON pm_project_invites (project_id, lower(email));
CREATE INDEX ix_pm_project_invites_email ON pm_project_invites (organization_id, lower(email));
