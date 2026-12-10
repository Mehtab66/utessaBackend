-- Projects Phase 3: views and reports — calendar/timeline dependencies, workload, saved filters,
-- time tracking, custom fields, per-project statuses, dashboards and CSV/Excel/PDF export support.

/* ── Settings: default hourly rate for budget / workload estimates ─────────── */
ALTER TABLE pm_settings
    ADD COLUMN default_hourly_cents INT,
    ADD CONSTRAINT ck_pm_settings_hourly CHECK (default_hourly_cents IS NULL OR default_hourly_cents >= 0);

/* ── Per-project board statuses (null project_id = practice defaults) ─────── */
ALTER TABLE pm_statuses
    ADD COLUMN project_id UUID REFERENCES pm_projects(id) ON DELETE CASCADE;

DROP INDEX IF EXISTS ux_pm_statuses_name;
CREATE UNIQUE INDEX ux_pm_statuses_practice_name
    ON pm_statuses (organization_id, LOWER(name)) WHERE project_id IS NULL;
CREATE UNIQUE INDEX ux_pm_statuses_project_name
    ON pm_statuses (organization_id, project_id, LOWER(name)) WHERE project_id IS NOT NULL;
CREATE INDEX idx_pm_statuses_project ON pm_statuses (project_id, position);

/* ── Task dependencies (Gantt) ────────────────────────────────────────────── */
CREATE TABLE pm_task_deps (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id       UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    predecessor_id   UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    successor_id     UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    kind             VARCHAR(10) NOT NULL DEFAULT 'FS',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_deps_kind CHECK (kind IN ('FS', 'SS', 'FF', 'SF')),
    CONSTRAINT ck_pm_deps_not_self CHECK (predecessor_id <> successor_id),
    CONSTRAINT ux_pm_deps UNIQUE (predecessor_id, successor_id)
);
CREATE INDEX idx_pm_deps_project ON pm_task_deps (project_id);
CREATE INDEX idx_pm_deps_succ ON pm_task_deps (successor_id);

/* ── Saved filters ────────────────────────────────────────────────────────── */
CREATE TABLE pm_saved_filters (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name             VARCHAR(80) NOT NULL,
    scope            VARCHAR(10) NOT NULL DEFAULT 'TASKS',
    project_id       UUID REFERENCES pm_projects(id) ON DELETE CASCADE,
    query_json       JSONB NOT NULL DEFAULT '{}'::jsonb,
    shared           BOOLEAN NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_filters_scope CHECK (scope IN ('TASKS', 'PROJECTS', 'MINE'))
);
CREATE INDEX idx_pm_filters_user ON pm_saved_filters (organization_id, user_id);

/* ── Time tracking ────────────────────────────────────────────────────────── */
CREATE TABLE pm_time_entries (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id       UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    task_id          UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    work_date        DATE NOT NULL,
    minutes          INT NOT NULL,
    note             VARCHAR(500),
    billable         BOOLEAN NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_time_minutes CHECK (minutes >= 1 AND minutes <= 24 * 60)
);
CREATE INDEX idx_pm_time_task ON pm_time_entries (task_id, work_date);
CREATE INDEX idx_pm_time_user ON pm_time_entries (organization_id, user_id, work_date);
CREATE INDEX idx_pm_time_project ON pm_time_entries (project_id, work_date);

/* ── Custom fields ────────────────────────────────────────────────────────── */
CREATE TABLE pm_custom_fields (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name             VARCHAR(80) NOT NULL,
    field_key        VARCHAR(40) NOT NULL,
    kind             VARCHAR(12) NOT NULL,
    options_json     JSONB,
    applies_to       VARCHAR(10) NOT NULL DEFAULT 'TASK',
    required         BOOLEAN NOT NULL DEFAULT FALSE,
    position         INT NOT NULL DEFAULT 0,
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_cf_kind CHECK (kind IN ('TEXT', 'NUMBER', 'DATE', 'SELECT', 'CHECKBOX')),
    CONSTRAINT ck_pm_cf_applies CHECK (applies_to IN ('TASK', 'PROJECT'))
);
CREATE UNIQUE INDEX ux_pm_cf_key ON pm_custom_fields (organization_id, field_key);
CREATE INDEX idx_pm_cf_org ON pm_custom_fields (organization_id, applies_to, position);

CREATE TABLE pm_custom_values (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    field_id         UUID NOT NULL REFERENCES pm_custom_fields(id) ON DELETE CASCADE,
    entity_type      VARCHAR(10) NOT NULL,
    entity_id        UUID NOT NULL,
    value_text       TEXT,
    value_number     NUMERIC(18, 4),
    value_date       DATE,
    value_bool       BOOLEAN,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_cv_entity CHECK (entity_type IN ('TASK', 'PROJECT')),
    CONSTRAINT ux_pm_cv UNIQUE (field_id, entity_type, entity_id)
);
CREATE INDEX idx_pm_cv_entity ON pm_custom_values (entity_type, entity_id);
