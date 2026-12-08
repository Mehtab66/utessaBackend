-- Time Clock upgrade: break types (paid rest / unpaid meal), automatic clock-out, pay rates,
-- PTO and sick balances with accruals, scheduled shifts, and alerts.

-- ── Practice rules ──────────────────────────────────────────────────────────
ALTER TABLE tc_settings
    ADD COLUMN rest_break_minutes      INTEGER      NOT NULL DEFAULT 10,    -- planned length of a rest break
    ADD COLUMN rest_break_paid         BOOLEAN      NOT NULL DEFAULT TRUE,  -- rest breaks count as worked time
    ADD COLUMN meal_break_minutes      INTEGER      NOT NULL DEFAULT 30,    -- unpaid meal break length
    ADD COLUMN meal_break_after_hours  NUMERIC(4,2)          DEFAULT 6,     -- ask about a meal break on longer shifts; null = never
    ADD COLUMN auto_clock_out_hours    NUMERIC(4,2)          DEFAULT 12,    -- close forgotten shifts; null = never
    ADD COLUMN ot_multiplier           NUMERIC(4,2) NOT NULL DEFAULT 1.5,   -- overtime pay = rate x this
    ADD COLUMN late_grace_minutes      INTEGER      NOT NULL DEFAULT 5,     -- minutes before a punch counts as late / left early
    ADD COLUMN early_clock_in_minutes  INTEGER,                             -- earliest clock-in before a scheduled shift; null = any time
    ADD COLUMN track_balances          BOOLEAN      NOT NULL DEFAULT FALSE, -- limit PTO / sick requests to the balance
    ADD COLUMN pto_accrual_per_hours   NUMERIC(6,2),                        -- 1 PTO hour per this many worked hours; null = none
    ADD COLUMN pto_cap_hours           NUMERIC(6,2),                        -- PTO balance stops growing here; null = no cap
    ADD COLUMN sick_accrual_per_hours  NUMERIC(6,2)          DEFAULT 30,    -- 1 sick hour per 30 worked hours
    ADD COLUMN sick_cap_hours          NUMERIC(6,2)          DEFAULT 40,
    ADD COLUMN email_alerts            BOOLEAN      NOT NULL DEFAULT TRUE;  -- also email Time Clock alerts

-- ── Shifts: paid and unpaid breaks, flags ───────────────────────────────────
-- break_minutes stays the UNPAID break total (taken off pay); paid rest breaks are kept apart.
ALTER TABLE tc_entries
    ADD COLUMN paid_break_minutes   INTEGER     NOT NULL DEFAULT 0,
    ADD COLUMN break_type           VARCHAR(10),                       -- REST | MEAL while on a break
    ADD COLUMN meal_taken           BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN meal_waived          BOOLEAN     NOT NULL DEFAULT FALSE, -- worked through the meal break
    ADD COLUMN break_over_minutes   INTEGER     NOT NULL DEFAULT 0,     -- rest break time past the planned length (unpaid)
    ADD COLUMN auto_closed          BOOLEAN     NOT NULL DEFAULT FALSE, -- clocked out by the system
    ADD CONSTRAINT tc_entries_paid_break_nonneg CHECK (paid_break_minutes >= 0);

-- ── Pay rates (dated, so a raise mid-period pays correctly) ─────────────────
CREATE TABLE tc_pay_rates (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    effective_from   DATE NOT NULL,
    hourly_rate      NUMERIC(10,2) NOT NULL,
    ot_exempt        BOOLEAN NOT NULL DEFAULT FALSE,   -- salaried / exempt: no overtime
    created_by       UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT tc_pay_rate_nonneg CHECK (hourly_rate >= 0),
    CONSTRAINT uq_tc_pay_rates_day UNIQUE (organization_id, user_id, effective_from)
);

-- ── PTO and sick balance ledger ─────────────────────────────────────────────
-- Accruals (posted when a timesheet is approved) and manual adjustments. Hours used come from
-- approved time off requests, so the balance = sum(ledger) - approved hours.
CREATE TABLE tc_balance_ledger (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    bank             VARCHAR(10) NOT NULL,      -- PTO | SICK
    kind             VARCHAR(12) NOT NULL,      -- ACCRUAL | ADJUSTMENT
    hours            NUMERIC(7,2) NOT NULL,
    timesheet_id     UUID,                      -- the approved timesheet an accrual came from
    note             TEXT,
    created_by       UUID,
    created_by_name  VARCHAR(255),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_tc_ledger_user ON tc_balance_ledger(organization_id, user_id, bank);
CREATE INDEX idx_tc_ledger_sheet ON tc_balance_ledger(timesheet_id);

-- ── Scheduled shifts ────────────────────────────────────────────────────────
CREATE TABLE tc_schedule_shifts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    starts_at        TIMESTAMPTZ NOT NULL,
    ends_at          TIMESTAMPTZ NOT NULL,
    note             TEXT,
    created_by       UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT tc_schedule_end_after_start CHECK (ends_at > starts_at)
);
CREATE INDEX idx_tc_schedule_org_start ON tc_schedule_shifts(organization_id, starts_at);
CREATE INDEX idx_tc_schedule_user_start ON tc_schedule_shifts(organization_id, user_id, starts_at);

-- ── Alerts ──────────────────────────────────────────────────────────────────
CREATE TABLE tc_alerts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,   -- who sees it
    kind             VARCHAR(30) NOT NULL,
    title            VARCHAR(255) NOT NULL,
    body             TEXT,
    link             VARCHAR(255),
    ref_key          VARCHAR(120),                                         -- stops the same alert twice
    read_at          TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_tc_alerts_user ON tc_alerts(organization_id, user_id, created_at DESC);
CREATE UNIQUE INDEX uq_tc_alerts_ref ON tc_alerts(organization_id, user_id, ref_key) WHERE ref_key IS NOT NULL;
