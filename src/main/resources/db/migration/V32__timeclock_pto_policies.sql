-- Time Clock Phase 1: time off that runs itself.
-- PTO / sick policies (assigned automatically from Staff employment type or role), company holidays,
-- blackout dates, time-off rules (notice, max off per day, auto-approve) and year-end carryover.

-- ── Time off policies ───────────────────────────────────────────────────────
-- Methods: NONE | PER_HOUR (1 hour per <rate> worked hours) | PER_PERIOD (<rate> hours each approved pay period)
--          | YEARLY (<rate> hours at the start of each policy year).
CREATE TABLE tc_pto_policies (
    id                       UUID PRIMARY KEY,
    organization_id          UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name                     VARCHAR(120) NOT NULL,
    is_default               BOOLEAN      NOT NULL DEFAULT FALSE,     -- used when nothing else matches
    employment_types         JSONB        NOT NULL DEFAULT '[]',      -- e.g. ["Full-time"] from the Staff record
    role_keys                JSONB        NOT NULL DEFAULT '[]',      -- practice role keys
    sort_order               INTEGER      NOT NULL DEFAULT 0,
    year_start               VARCHAR(12)  NOT NULL DEFAULT 'JAN1',    -- JAN1 | HIRE_DATE
    pto_method               VARCHAR(12)  NOT NULL DEFAULT 'NONE',
    pto_rate                 NUMERIC(7,2),
    pto_tiers                JSONB        NOT NULL DEFAULT '[]',      -- [{"afterYears":3,"rate":...}] by years of service
    pto_cap                  NUMERIC(7,2),                            -- balance stops growing here; null = no cap
    pto_carryover            NUMERIC(7,2),                            -- kept at year start; null = all, 0 = none
    pto_waiting_days         INTEGER      NOT NULL DEFAULT 0,         -- days after hire before it can be used
    sick_method              VARCHAR(12)  NOT NULL DEFAULT 'NONE',
    sick_rate                NUMERIC(7,2),
    sick_cap                 NUMERIC(7,2),
    sick_carryover           NUMERIC(7,2),
    sick_waiting_days        INTEGER      NOT NULL DEFAULT 0,
    prorate_first_year       BOOLEAN      NOT NULL DEFAULT TRUE,      -- YEARLY: part of a year for new hires
    holiday_hours            NUMERIC(5,2) NOT NULL DEFAULT 8,         -- paid hours per company holiday; 0 = unpaid
    holiday_work_multiplier  NUMERIC(4,2),                            -- worked on a holiday: rate x this; null = normal pay
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT tc_policy_rates_nonneg CHECK (COALESCE(pto_rate, 0) >= 0 AND COALESCE(sick_rate, 0) >= 0)
);
CREATE INDEX idx_tc_policies_org ON tc_pto_policies(organization_id, sort_order);
CREATE UNIQUE INDEX uq_tc_policies_default ON tc_pto_policies(organization_id) WHERE is_default;

-- A person placed on a policy by hand (overrides the automatic match).
CREATE TABLE tc_policy_assignments (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    policy_id        UUID NOT NULL REFERENCES tc_pto_policies(id) ON DELETE CASCADE,
    created_by       UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_tc_policy_assignment UNIQUE (organization_id, user_id)
);

-- ── Company holidays ────────────────────────────────────────────────────────
CREATE TABLE tc_holidays (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    holiday_date     DATE NOT NULL,
    name             VARCHAR(120) NOT NULL,
    rule_key         VARCHAR(40),                        -- how to find next year's date (US_THANKSGIVING, FIXED_12_25 …)
    recurring        BOOLEAN NOT NULL DEFAULT TRUE,      -- added again for next year automatically
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_tc_holiday_day UNIQUE (organization_id, holiday_date)
);

-- ── Blackout dates (no vacation / personal time off) ────────────────────────
CREATE TABLE tc_blackouts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    start_date       DATE NOT NULL,
    end_date         DATE NOT NULL,
    name             VARCHAR(120) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT tc_blackout_dates CHECK (end_date >= start_date)
);
CREATE INDEX idx_tc_blackouts_org ON tc_blackouts(organization_id, start_date);

-- ── Time off rules ──────────────────────────────────────────────────────────
ALTER TABLE tc_settings
    ADD COLUMN auto_approve_pto           BOOLEAN NOT NULL DEFAULT FALSE, -- approve requests that pass every rule
    ADD COLUMN max_off_per_day            INTEGER,                        -- most people off on one day; null = no limit
    ADD COLUMN min_notice_days            INTEGER,                        -- vacation / personal asked this many days ahead
    ADD COLUMN remove_shifts_on_time_off  BOOLEAN NOT NULL DEFAULT TRUE;  -- approved time off clears scheduled shifts

-- ── Ledger: yearly grants, year-end expiry, once-only keys ──────────────────
-- kind: ACCRUAL | ADJUSTMENT | GRANT (yearly amount) | EXPIRED (over the carryover limit at year start)
ALTER TABLE tc_balance_ledger ADD COLUMN ref_key VARCHAR(120);
CREATE UNIQUE INDEX uq_tc_ledger_ref ON tc_balance_ledger(organization_id, user_id, ref_key) WHERE ref_key IS NOT NULL;

-- ── Move each practice's current accrual rules into an "Everyone" policy ────
INSERT INTO tc_pto_policies (id, organization_id, name, is_default, pto_method, pto_rate, pto_cap,
                             sick_method, sick_rate, sick_cap)
SELECT md5(random()::text || clock_timestamp()::text || s.organization_id::text)::uuid,
       s.organization_id, 'Everyone', TRUE,
       CASE WHEN s.pto_accrual_per_hours IS NULL THEN 'NONE' ELSE 'PER_HOUR' END, s.pto_accrual_per_hours, s.pto_cap_hours,
       CASE WHEN s.sick_accrual_per_hours IS NULL THEN 'NONE' ELSE 'PER_HOUR' END, s.sick_accrual_per_hours, s.sick_cap_hours
FROM tc_settings s;
