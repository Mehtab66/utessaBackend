-- Projects module ("pm"): projects, tasks on a board, checklists, comments, templates and alerts.
-- Statuses are practice-wide (Backlog / To do / In progress / Done by default, created on first use).

CREATE TABLE pm_settings (
    organization_id  UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    timezone         VARCHAR(60) NOT NULL DEFAULT 'America/New_York',
    reminders        BOOLEAN NOT NULL DEFAULT TRUE,
    due_soon_days    INT NOT NULL DEFAULT 1,
    email_alerts     BOOLEAN NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE pm_statuses (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name             VARCHAR(40) NOT NULL,
    tone             VARCHAR(20) NOT NULL DEFAULT 'gray',
    position         INT NOT NULL DEFAULT 0,
    is_done          BOOLEAN NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_statuses_org ON pm_statuses (organization_id, position);

CREATE TABLE pm_projects (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name               VARCHAR(200) NOT NULL,
    description        TEXT,
    owner_user_id      UUID REFERENCES users(id) ON DELETE SET NULL,
    status             VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    start_date         DATE,
    end_date           DATE,
    created_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_projects_status CHECK (status IN ('ACTIVE', 'ON_HOLD', 'DONE'))
);
CREATE INDEX idx_pm_projects_org ON pm_projects (organization_id, created_at DESC);

CREATE TABLE pm_tasks (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id         UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    title              VARCHAR(300) NOT NULL,
    notes              TEXT,
    status_id          UUID NOT NULL REFERENCES pm_statuses(id),
    assignee_user_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    start_date         DATE,
    due_date           DATE,
    priority           VARCHAR(10) NOT NULL DEFAULT 'NORMAL',
    position           INT NOT NULL DEFAULT 0,
    completed_at       TIMESTAMPTZ,
    link_type          VARCHAR(20),
    link_id            UUID,
    link_label         VARCHAR(200),
    created_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_tasks_priority CHECK (priority IN ('LOW', 'NORMAL', 'HIGH')),
    CONSTRAINT ck_pm_tasks_link CHECK (link_type IS NULL OR link_type IN ('PATIENT', 'PROVIDER'))
);
CREATE INDEX idx_pm_tasks_project ON pm_tasks (project_id, status_id, position);
CREATE INDEX idx_pm_tasks_assignee ON pm_tasks (organization_id, assignee_user_id);
CREATE INDEX idx_pm_tasks_due ON pm_tasks (organization_id, due_date) WHERE completed_at IS NULL;

CREATE TABLE pm_task_checks (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    task_id          UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    text             VARCHAR(300) NOT NULL,
    done             BOOLEAN NOT NULL DEFAULT FALSE,
    position         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_task_checks_task ON pm_task_checks (task_id, position);

CREATE TABLE pm_comments (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    task_id          UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    author_user_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    body             TEXT NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_comments_task ON pm_comments (task_id, created_at);

CREATE TABLE pm_activity (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id       UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    task_id          UUID REFERENCES pm_tasks(id) ON DELETE CASCADE,
    user_id          UUID REFERENCES users(id) ON DELETE SET NULL,
    text             VARCHAR(500) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_activity_task ON pm_activity (task_id, created_at DESC);
CREATE INDEX idx_pm_activity_project ON pm_activity (project_id, created_at DESC);

-- Templates the practice saved. Built-in templates live in code.
CREATE TABLE pm_templates (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name               VARCHAR(200) NOT NULL,
    description        TEXT,
    tasks              JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_templates_org ON pm_templates (organization_id, name);

CREATE TABLE pm_alerts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind             VARCHAR(30) NOT NULL,
    title            VARCHAR(255) NOT NULL,
    body             TEXT,
    link             VARCHAR(300),
    ref_key          VARCHAR(200),
    read_at          TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_alerts_user ON pm_alerts (organization_id, user_id, created_at DESC);
CREATE INDEX idx_pm_alerts_ref ON pm_alerts (organization_id, user_id, ref_key);

-- Billing: Projects is a paid module like the others.
ALTER TABLE subscription_items DROP CONSTRAINT ck_subscription_items_module;
ALTER TABLE subscription_items ADD CONSTRAINT ck_subscription_items_module
    CHECK (module_key IN ('crm', 'ops', 'mkt', 'tc', 'pm', 'seat'));

-- Practices that already changed their role settings: give the new pages to roles as the defaults do
-- ("projects" for every role, "pmadmin" for owner, admin and office manager).
UPDATE org_role_permissions
   SET permissions = permissions || '["projects"]'::jsonb
 WHERE NOT permissions ? 'projects';
UPDATE org_role_permissions
   SET permissions = permissions || '["pmadmin"]'::jsonb
 WHERE role IN ('OWNER', 'ADMIN', 'MANAGER') AND NOT permissions ? 'pmadmin';
UPDATE org_roles
   SET permissions = permissions || '["projects"]'::jsonb
 WHERE builtin_role IS NULL AND NOT permissions ? 'projects';
