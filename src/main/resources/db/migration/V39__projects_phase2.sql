-- Projects Phase 2: healthcare operations — role queues, clinical flag, SLA/escalation,
-- recurring tasks, daily checklists with sign-off, shift handover, auto-tasks from CRM/Ops,
-- compliance calendar, and text alerts that never carry patient details.

/* ── Settings ─────────────────────────────────────────────────────────────── */
ALTER TABLE pm_settings
    ADD COLUMN text_alerts     BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN auto_from_crm   BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN auto_from_ops   BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN auto_project_id UUID REFERENCES pm_projects(id) ON DELETE SET NULL;

/* ── Role queues ──────────────────────────────────────────────────────────── */
CREATE TABLE pm_queues (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name             VARCHAR(80) NOT NULL,
    role_key         VARCHAR(40),
    description      TEXT,
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    position         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX ux_pm_queues_name ON pm_queues (organization_id, LOWER(name));
CREATE INDEX idx_pm_queues_org ON pm_queues (organization_id, position);

-- Extra people on a queue beyond everyone who holds role_key.
CREATE TABLE pm_queue_members (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    queue_id         UUID NOT NULL REFERENCES pm_queues(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ux_pm_queue_members UNIQUE (queue_id, user_id)
);

/* ── SLA policies ─────────────────────────────────────────────────────────── */
CREATE TABLE pm_sla_policies (
    id                  UUID PRIMARY KEY,
    organization_id     UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name                VARCHAR(120) NOT NULL,
    match_priority      VARCHAR(10),
    match_clinical      BOOLEAN,
    complete_hours      INT NOT NULL,
    warn_hours_before   INT NOT NULL DEFAULT 2,
    escalate_queue_id   UUID REFERENCES pm_queues(id) ON DELETE SET NULL,
    escalate_role_key   VARCHAR(40),
    active              BOOLEAN NOT NULL DEFAULT TRUE,
    position            INT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_sla_priority CHECK (match_priority IS NULL OR match_priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT', 'STAT')),
    CONSTRAINT ck_pm_sla_hours CHECK (complete_hours >= 1 AND complete_hours <= 720),
    CONSTRAINT ck_pm_sla_warn CHECK (warn_hours_before >= 0 AND warn_hours_before < complete_hours)
);
CREATE UNIQUE INDEX ux_pm_sla_name ON pm_sla_policies (organization_id, LOWER(name));
CREATE INDEX idx_pm_sla_org ON pm_sla_policies (organization_id, position);

/* ── Task healthcare fields ───────────────────────────────────────────────── */
ALTER TABLE pm_tasks
    ADD COLUMN clinical        BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN queue_id        UUID REFERENCES pm_queues(id) ON DELETE SET NULL,
    ADD COLUMN sla_policy_id   UUID REFERENCES pm_sla_policies(id) ON DELETE SET NULL,
    ADD COLUMN sla_due_at      TIMESTAMPTZ,
    ADD COLUMN sla_breached_at TIMESTAMPTZ,
    ADD COLUMN escalated_at    TIMESTAMPTZ,
    ADD COLUMN recurrence_id   UUID,
    ADD COLUMN source_key      VARCHAR(120);

CREATE INDEX idx_pm_tasks_queue ON pm_tasks (organization_id, queue_id) WHERE queue_id IS NOT NULL AND deleted_at IS NULL;
CREATE INDEX idx_pm_tasks_sla ON pm_tasks (organization_id, sla_due_at)
    WHERE completed_at IS NULL AND sla_due_at IS NOT NULL AND deleted_at IS NULL;
CREATE UNIQUE INDEX ux_pm_tasks_source ON pm_tasks (organization_id, source_key) WHERE source_key IS NOT NULL;

/* ── Recurring task templates ─────────────────────────────────────────────── */
CREATE TABLE pm_recurrences (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    project_id       UUID NOT NULL REFERENCES pm_projects(id) ON DELETE CASCADE,
    title            VARCHAR(300) NOT NULL,
    notes            TEXT,
    priority         VARCHAR(10) NOT NULL DEFAULT 'NORMAL',
    clinical         BOOLEAN NOT NULL DEFAULT FALSE,
    queue_id         UUID REFERENCES pm_queues(id) ON DELETE SET NULL,
    status_id        UUID REFERENCES pm_statuses(id) ON DELETE SET NULL,
    milestone_id     UUID REFERENCES pm_milestones(id) ON DELETE SET NULL,
    category_id      UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    department_id    UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    location_id      UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    assignee_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    frequency        VARCHAR(10) NOT NULL,
    interval_n       INT NOT NULL DEFAULT 1,
    by_weekday       VARCHAR(40),
    next_run_date    DATE NOT NULL,
    until_date       DATE,
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    last_task_id     UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_rec_freq CHECK (frequency IN ('DAILY', 'WEEKLY', 'MONTHLY')),
    CONSTRAINT ck_pm_rec_interval CHECK (interval_n >= 1 AND interval_n <= 90),
    CONSTRAINT ck_pm_rec_priority CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT', 'STAT'))
);
CREATE INDEX idx_pm_rec_next ON pm_recurrences (organization_id, next_run_date) WHERE active = TRUE;
ALTER TABLE pm_tasks
    ADD CONSTRAINT fk_pm_tasks_recurrence FOREIGN KEY (recurrence_id) REFERENCES pm_recurrences(id) ON DELETE SET NULL;

/* ── Task checklist sign-off ──────────────────────────────────────────────── */
ALTER TABLE pm_task_checks
    ADD COLUMN requires_sign_off     BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN signed_off_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN signed_off_at         TIMESTAMPTZ;

/* ── Daily practice checklists ────────────────────────────────────────────── */
CREATE TABLE pm_checklist_templates (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name             VARCHAR(120) NOT NULL,
    location_id      UUID REFERENCES pm_options(id) ON DELETE SET NULL,
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    position         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX ux_pm_checklist_tpl_name ON pm_checklist_templates (organization_id, LOWER(name));

CREATE TABLE pm_checklist_template_items (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    template_id      UUID NOT NULL REFERENCES pm_checklist_templates(id) ON DELETE CASCADE,
    text             VARCHAR(300) NOT NULL,
    requires_sign_off BOOLEAN NOT NULL DEFAULT FALSE,
    position         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_checklist_tpl_items ON pm_checklist_template_items (template_id, position);

CREATE TABLE pm_checklist_runs (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    template_id      UUID NOT NULL REFERENCES pm_checklist_templates(id) ON DELETE CASCADE,
    run_date         DATE NOT NULL,
    status           VARCHAR(10) NOT NULL DEFAULT 'OPEN',
    completed_at     TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_checklist_run_status CHECK (status IN ('OPEN', 'DONE')),
    CONSTRAINT ux_pm_checklist_run UNIQUE (template_id, run_date)
);
CREATE INDEX idx_pm_checklist_runs_day ON pm_checklist_runs (organization_id, run_date);

CREATE TABLE pm_checklist_run_items (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    run_id               UUID NOT NULL REFERENCES pm_checklist_runs(id) ON DELETE CASCADE,
    text                 VARCHAR(300) NOT NULL,
    requires_sign_off    BOOLEAN NOT NULL DEFAULT FALSE,
    done                 BOOLEAN NOT NULL DEFAULT FALSE,
    signed_off_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    signed_off_at        TIMESTAMPTZ,
    position             INT NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_checklist_run_items ON pm_checklist_run_items (run_id, position);

/* ── Shift handover ───────────────────────────────────────────────────────── */
CREATE TABLE pm_handovers (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    from_user_id     UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    to_user_id       UUID REFERENCES users(id) ON DELETE SET NULL,
    to_queue_id      UUID REFERENCES pm_queues(id) ON DELETE SET NULL,
    shift_date       DATE NOT NULL,
    summary          TEXT NOT NULL,
    open_task_count  INT NOT NULL DEFAULT 0,
    notes            TEXT,
    acknowledged_at  TIMESTAMPTZ,
    acknowledged_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_handover_target CHECK (to_user_id IS NOT NULL OR to_queue_id IS NOT NULL)
);
CREATE INDEX idx_pm_handovers_to ON pm_handovers (organization_id, to_user_id, acknowledged_at);
CREATE INDEX idx_pm_handovers_queue ON pm_handovers (organization_id, to_queue_id, acknowledged_at);

CREATE TABLE pm_handover_tasks (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    handover_id      UUID NOT NULL REFERENCES pm_handovers(id) ON DELETE CASCADE,
    task_id          UUID NOT NULL REFERENCES pm_tasks(id) ON DELETE CASCADE,
    task_title       VARCHAR(300) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_pm_handover_tasks ON pm_handover_tasks (handover_id);

/* ── Compliance calendar ──────────────────────────────────────────────────── */
CREATE TABLE pm_compliance_items (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    title                VARCHAR(200) NOT NULL,
    description          TEXT,
    cadence              VARCHAR(12) NOT NULL,
    next_due             DATE NOT NULL,
    owner_user_id        UUID REFERENCES users(id) ON DELETE SET NULL,
    queue_id             UUID REFERENCES pm_queues(id) ON DELETE SET NULL,
    project_id           UUID REFERENCES pm_projects(id) ON DELETE SET NULL,
    clinical             BOOLEAN NOT NULL DEFAULT FALSE,
    active               BOOLEAN NOT NULL DEFAULT TRUE,
    last_generated_task_id UUID,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_pm_compliance_cadence CHECK (cadence IN ('ONCE', 'MONTHLY', 'QUARTERLY', 'YEARLY'))
);
CREATE INDEX idx_pm_compliance_due ON pm_compliance_items (organization_id, next_due) WHERE active = TRUE;
