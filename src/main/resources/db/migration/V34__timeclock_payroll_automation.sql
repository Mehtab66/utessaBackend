-- Phase 3: timesheets that approve themselves, fix requests, double time, overtime warnings,
-- closed pay periods and payroll exports.

-- ── Settings ───────────────────────────────────────────────────────────────
ALTER TABLE tc_settings
    ADD COLUMN auto_submit_timesheets   BOOLEAN NOT NULL DEFAULT TRUE,   -- open timesheets are sent in for people after the period
    ADD COLUMN auto_approve_timesheets  BOOLEAN NOT NULL DEFAULT TRUE,   -- timesheets with nothing to check are approved
    ADD COLUMN timesheet_grace_hours    INTEGER NOT NULL DEFAULT 24,     -- wait this long after the period ends
    ADD COLUMN auto_apply_fixes         BOOLEAN NOT NULL DEFAULT TRUE,   -- fix requests that match the schedule are applied
    ADD COLUMN daily_dt_hours           NUMERIC(5,2),                    -- double time after this many hours a day; null = none
    ADD COLUMN dt_multiplier            NUMERIC(4,2) NOT NULL DEFAULT 2.00,
    ADD COLUMN ot_warning_hours         NUMERIC(5,2) DEFAULT 4,          -- warn this many hours before weekly overtime; null = off
    ADD COLUMN weekly_summary           BOOLEAN NOT NULL DEFAULT TRUE,   -- Monday summary for managers
    ADD COLUMN auto_close_periods       BOOLEAN NOT NULL DEFAULT TRUE,   -- close the period once every timesheet is approved
    ADD COLUMN payroll_format           VARCHAR(20) NOT NULL DEFAULT 'GENERIC'; -- GENERIC | GUSTO | ADP | PAYCHEX | QUICKBOOKS

-- ── Timesheets: decided automatically, and why not ─────────────────────────
ALTER TABLE tc_timesheets
    ADD COLUMN auto_decided  BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN issues        JSONB NOT NULL DEFAULT '[]'::jsonb;

-- ── Requests to fix a shift (or add a missing one) ─────────────────────────
CREATE TABLE tc_entry_fixes (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL,
    entry_id         UUID,                                -- null = add a missing shift
    clock_in         TIMESTAMPTZ NOT NULL,
    clock_out        TIMESTAMPTZ NOT NULL,
    break_minutes    INTEGER NOT NULL DEFAULT 0,
    reason           TEXT NOT NULL,
    status           VARCHAR(20) NOT NULL,                -- PENDING | APPROVED | DENIED | CANCELLED
    decided_by       UUID,
    decided_by_name  VARCHAR(255),
    decided_at       TIMESTAMPTZ,
    decision_note    TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT tc_fix_end_after_start CHECK (clock_out > clock_in)
);
CREATE INDEX idx_tc_fixes_org ON tc_entry_fixes(organization_id, status);
CREATE INDEX idx_tc_fixes_user ON tc_entry_fixes(organization_id, user_id);

-- ── Closed pay periods (a snapshot of what went to payroll) ────────────────
CREATE TABLE tc_pay_periods (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    period_start       DATE NOT NULL,
    period_end         DATE NOT NULL,
    closed_at          TIMESTAMPTZ NOT NULL,
    closed_by          UUID,
    closed_by_name     VARCHAR(255),
    auto_closed        BOOLEAN NOT NULL DEFAULT FALSE,
    people             INTEGER NOT NULL DEFAULT 0,
    regular_minutes    BIGINT NOT NULL DEFAULT 0,
    overtime_minutes   BIGINT NOT NULL DEFAULT 0,
    double_minutes     BIGINT NOT NULL DEFAULT 0,
    pto_minutes        BIGINT NOT NULL DEFAULT 0,
    gross_pay          NUMERIC(12,2),
    exported_at        TIMESTAMPTZ,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_tc_pay_period UNIQUE (organization_id, period_start)
);

-- ── Employee IDs used by the payroll provider ──────────────────────────────
CREATE TABLE tc_payroll_ids (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL,
    payroll_id       VARCHAR(50) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_tc_payroll_id_user UNIQUE (organization_id, user_id)
);
