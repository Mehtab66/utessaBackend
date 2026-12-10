-- Projects Phase 4: automation rules, approvals, CSV import, daily summary email, AI summaries.

ALTER TABLE pm_settings
    ADD COLUMN daily_summary_email BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN daily_summary_hour INT,
    ADD COLUMN ai_task_summaries BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN ai_deadline_warnings BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN last_daily_summary_on DATE,
    ADD CONSTRAINT ck_pm_settings_summary_hour CHECK (daily_summary_hour IS NULL OR (daily_summary_hour >= 0 AND daily_summary_hour <= 23));

/* ── When this → do that ─────────────────────────────────────────────────── */
CREATE TABLE pm_automation_rules (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name                 VARCHAR(120) NOT NULL,
    active               BOOLEAN NOT NULL DEFAULT TRUE,
    trigger_type         VARCHAR(30) NOT NULL,
    trigger_json         JSONB NOT NULL DEFAULT '{}'::jsonb,
    action_type          VARCHAR(30) NOT NULL,
    action_json          JSONB NOT NULL DEFAULT '{}'::jsonb,
    require_approval     BOOLEAN NOT NULL DEFAULT FALSE,
    position             INT NOT NULL DEFAULT 0,
    created_by_user_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_rule_trigger CHECK (trigger_type IN (
        'TASK_CREATED', 'TASK_DONE', 'TASK_STAT', 'TASK_OVERDUE', 'PRIORITY_IS'
    )),
    CONSTRAINT ck_pm_rule_action CHECK (action_type IN (
        'NOTIFY_LEADS', 'SET_PRIORITY', 'ASSIGN_QUEUE', 'CREATE_FOLLOWUP', 'MARK_CLINICAL'
    ))
);
CREATE INDEX idx_pm_rules_org ON pm_automation_rules (organization_id, active, position);

CREATE TABLE pm_approval_requests (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    rule_id              UUID REFERENCES pm_automation_rules(id) ON DELETE SET NULL,
    task_id              UUID REFERENCES pm_tasks(id) ON DELETE SET NULL,
    project_id           UUID REFERENCES pm_projects(id) ON DELETE SET NULL,
    status               VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    payload_json         JSONB NOT NULL DEFAULT '{}'::jsonb,
    requested_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    decided_by_user_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    decided_at           TIMESTAMPTZ,
    note                 VARCHAR(500),
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_approval_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED'))
);
CREATE INDEX idx_pm_approvals_org ON pm_approval_requests (organization_id, status, created_at DESC);

/* ── CSV import ──────────────────────────────────────────────────────────── */
CREATE TABLE pm_import_jobs (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    kind                 VARCHAR(20) NOT NULL DEFAULT 'TASKS',
    status               VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    filename             VARCHAR(255),
    project_id           UUID REFERENCES pm_projects(id) ON DELETE SET NULL,
    row_count            INT NOT NULL DEFAULT 0,
    success_count        INT NOT NULL DEFAULT 0,
    error_count          INT NOT NULL DEFAULT 0,
    created_by_user_id   UUID REFERENCES users(id) ON DELETE SET NULL,
    started_at           TIMESTAMPTZ,
    finished_at          TIMESTAMPTZ,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_import_kind CHECK (kind IN ('TASKS')),
    CONSTRAINT ck_pm_import_status CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'FAILED'))
);
CREATE INDEX idx_pm_import_org ON pm_import_jobs (organization_id, created_at DESC);

CREATE TABLE pm_import_logs (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    job_id               UUID NOT NULL REFERENCES pm_import_jobs(id) ON DELETE CASCADE,
    row_number           INT,
    level                VARCHAR(10) NOT NULL DEFAULT 'INFO',
    message              VARCHAR(1000) NOT NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_import_log_level CHECK (level IN ('INFO', 'WARN', 'ERROR'))
);
CREATE INDEX idx_pm_import_logs_job ON pm_import_logs (job_id, row_number);

/* ── AI summary cache ────────────────────────────────────────────────────── */
CREATE TABLE pm_ai_summaries (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    entity_type          VARCHAR(10) NOT NULL,
    entity_id            UUID NOT NULL,
    kind                 VARCHAR(20) NOT NULL,
    summary_text         TEXT NOT NULL,
    risk_level           VARCHAR(10),
    model                VARCHAR(80),
    source_hash          VARCHAR(64),
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_ai_entity CHECK (entity_type IN ('TASK', 'PROJECT')),
    CONSTRAINT ck_pm_ai_kind CHECK (kind IN ('SUMMARY', 'DEADLINE_RISK')),
    CONSTRAINT ck_pm_ai_risk CHECK (risk_level IS NULL OR risk_level IN ('LOW', 'MED', 'HIGH')),
    CONSTRAINT ux_pm_ai_summary UNIQUE (entity_type, entity_id, kind)
);
CREATE INDEX idx_pm_ai_org ON pm_ai_summaries (organization_id, kind, updated_at DESC);
