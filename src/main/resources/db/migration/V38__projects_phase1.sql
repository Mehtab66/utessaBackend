-- Projects Phase 1: richer projects (members, private projects, milestones, budget), richer tasks
-- (subtasks, several assignees, watchers, reporter, STAT priority, categories, departments, locations,
-- labels, attachments), trash (soft delete) and an audit trail that can't be changed.

/* ── Practice lists: categories, departments, locations and labels ───────────── */
CREATE TABLE pm_options (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    kind             VARCHAR(20) NOT NULL,
    name             VARCHAR(80) NOT NULL,
    tone             VARCHAR(20) NOT NULL DEFAULT 'gray',
    position         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_options_kind CHECK (kind IN ('CATEGORY', 'DEPARTMENT', 'LOCATION', 'LABEL'))
);
CREATE UNIQUE INDEX ux_pm_options_name ON pm_options (organization_id, kind, LOWER(name));
CREATE INDEX idx_pm_options_org ON pm_options (organization_id, kind, position);

-- Set once the default healthcare categories have been created, so removing them all doesn't bring them back.
ALTER TABLE pm_settings ADD COLUMN categories_seeded BOOLEAN NOT NULL DEFAULT FALSE;

/* ── Projects ───────────────────────────────────────────────────────────────── */
ALTER TABLE pm_projects DROP CONSTRAINT ck_pm_projects_status;
UPDATE pm_projects SET status = 'COMPLETED' WHERE status = 'DONE';
ALTER TABLE pm_projects ADD CONSTRAINT ck_pm_projects_status
    CHECK (status IN ('PLANNED', 'ACTIVE', 'ON_HOLD', 'COMPLETED', 'ARCHIVED'));

ALTER TABLE pm_projects
    ADD COLUMN priority           VARCHAR(10) NOT NULL DEFAULT 'NORMAL',
    ADD COLUMN color              VARCHAR(20) NOT NULL DEFAULT 'blue',
    ADD COLUMN category_id        UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    ADD COLUMN department_id      UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    ADD COLUMN location_id        UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    ADD COLUMN budget_cents       BIGINT,
    ADD COLUMN visibility         VARCHAR(10) NOT NULL DEFAULT 'OPEN',
    ADD COLUMN archived_at        TIMESTAMPTZ,
    ADD COLUMN deleted_at         TIMESTAMPTZ,
    ADD COLUMN deleted_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_pm_projects_priority CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT')),
    ADD CONSTRAINT ck_pm_projects_visibility CHECK (visibility IN ('OPEN', 'PRIVATE')),
    ADD CONSTRAINT ck_pm_projects_budget CHECK (budget_cents IS NULL OR budget_cents >= 0);
CREATE INDEX idx_pm_projects_deleted ON pm_projects (organization_id, deleted_at);

-- Project members and their role in the project. The project owner is always a lead.
CREATE TABLE pm_project_members (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id       UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    role             VARCHAR(10) NOT NULL DEFAULT 'MEMBER',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_members_role CHECK (role IN ('LEAD', 'EDITOR', 'MEMBER', 'VIEWER')),
    CONSTRAINT ux_pm_members UNIQUE (project_id, user_id)
);
CREATE INDEX idx_pm_members_user ON pm_project_members (organization_id, user_id);
INSERT INTO pm_project_members (id, organization_id, project_id, user_id, role)
SELECT gen_random_uuid(), organization_id, id, owner_user_id, 'LEAD'
  FROM pm_projects WHERE owner_user_id IS NOT NULL;

-- Milestones: key dates that group tasks.
CREATE TABLE pm_milestones (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id       UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    name             VARCHAR(200) NOT NULL,
    description      TEXT,
    due_date         DATE,
    done_at          TIMESTAMPTZ,
    position         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_milestones_project ON pm_milestones (project_id, position);

/* ── Tasks ──────────────────────────────────────────────────────────────────── */
ALTER TABLE pm_tasks DROP CONSTRAINT ck_pm_tasks_priority;
ALTER TABLE pm_tasks ADD CONSTRAINT ck_pm_tasks_priority CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT', 'STAT'));

ALTER TABLE pm_tasks
    ADD COLUMN parent_id          UUID REFERENCES pm_tasks(id) ON DELETE CASCADE,
    ADD COLUMN milestone_id       UUID REFERENCES pm_milestones(id) ON DELETE SET NULL,
    ADD COLUMN reporter_user_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN category_id        UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    ADD COLUMN department_id      UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    ADD COLUMN location_id        UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    ADD COLUMN deleted_at         TIMESTAMPTZ,
    ADD COLUMN deleted_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    -- True when the task went to the trash because its project or parent task did (restored with it).
    ADD COLUMN deleted_with_parent BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX idx_pm_tasks_parent ON pm_tasks (parent_id);
CREATE INDEX idx_pm_tasks_milestone ON pm_tasks (milestone_id);
CREATE INDEX idx_pm_tasks_deleted ON pm_tasks (organization_id, deleted_at);
UPDATE pm_tasks SET reporter_user_id = created_by_user_id;

-- Assignees (several per task) and watchers.
CREATE TABLE pm_task_people (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    task_id          UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind             VARCHAR(10) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_task_people_kind CHECK (kind IN ('ASSIGNEE', 'WATCHER')),
    CONSTRAINT ux_pm_task_people UNIQUE (task_id, user_id, kind)
);
CREATE INDEX idx_pm_task_people_user ON pm_task_people (organization_id, user_id, kind);
INSERT INTO pm_task_people (id, organization_id, task_id, user_id, kind)
SELECT gen_random_uuid(), organization_id, id, assignee_user_id, 'ASSIGNEE'
  FROM pm_tasks WHERE assignee_user_id IS NOT NULL;
ALTER TABLE pm_tasks DROP COLUMN assignee_user_id;

CREATE TABLE pm_task_labels (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    task_id          UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    label_id         UUID NOT NULL REFERENCES pm_options(id) ON DELETE CASCADE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ux_pm_task_labels UNIQUE (task_id, label_id)
);
CREATE INDEX idx_pm_task_labels_label ON pm_task_labels (label_id);

-- Attachments: an uploaded file, a web link, or a file in the Operations document vault.
CREATE TABLE pm_attachments (
    id                  UUID PRIMARY KEY,
    organization_id     UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    task_id             UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    kind                VARCHAR(10) NOT NULL,
    name                VARCHAR(255) NOT NULL,
    url                 VARCHAR(2000),
    content_type        VARCHAR(150),
    size_bytes          BIGINT,
    vault_file_id       UUID,
    uploaded_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_attachments_kind CHECK (kind IN ('FILE', 'LINK', 'VAULT'))
);
CREATE INDEX idx_pm_attachments_task ON pm_attachments (task_id, created_at);

CREATE TABLE pm_attachment_blobs (
    attachment_id UUID PRIMARY KEY REFERENCES pm_attachments(id) ON DELETE CASCADE,
    data          BYTEA NOT NULL
);

/* ── Audit trail ────────────────────────────────────────────────────────────── */
-- Who did what and when, including every view of a task linked to a patient. Rows can be added
-- but never changed or removed (no foreign keys, so they outlive the projects and tasks they name).
CREATE TABLE pm_audit (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL,
    user_id          UUID,
    user_name        VARCHAR(200),
    action           VARCHAR(40) NOT NULL,
    project_id       UUID,
    project_name     VARCHAR(200),
    task_id          UUID,
    task_title       VARCHAR(300),
    patient_linked   BOOLEAN NOT NULL DEFAULT FALSE,
    details          VARCHAR(1000),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_audit_org ON pm_audit (organization_id, created_at DESC);
CREATE INDEX idx_pm_audit_project ON pm_audit (project_id, created_at DESC);
CREATE INDEX idx_pm_audit_task ON pm_audit (task_id, created_at DESC);

CREATE FUNCTION pm_audit_read_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'The Projects audit trail can''t be changed or deleted.';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_pm_audit_read_only
    BEFORE UPDATE OR DELETE ON pm_audit
    FOR EACH ROW EXECUTE FUNCTION pm_audit_read_only();
