-- Time Clock Phase 2: a schedule that builds itself.
-- Repeating shift patterns, draft/published shifts, staff availability, open shifts that staff can pick up,
-- shift give-aways with automatic checks, and appointment-based staffing.

-- ── Shifts: draft or published, and which pattern made them ────────────────
ALTER TABLE tc_schedule_shifts
    ADD COLUMN status      VARCHAR(20) NOT NULL DEFAULT 'PUBLISHED',   -- DRAFT | PUBLISHED
    ADD COLUMN pattern_id  UUID,                                       -- set when a repeating pattern made it
    ADD COLUMN edited      BOOLEAN NOT NULL DEFAULT FALSE;             -- changed by hand after the pattern made it
CREATE INDEX idx_tc_schedule_pattern ON tc_schedule_shifts(pattern_id);

-- ── Repeating shift patterns ("Maria works Mon–Fri 8–4") ───────────────────
CREATE TABLE tc_shift_patterns (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    weekdays         JSONB NOT NULL DEFAULT '[]'::jsonb,   -- ISO day numbers, 1 = Monday … 7 = Sunday
    start_time       TIME NOT NULL,
    end_time         TIME NOT NULL,                       -- at or before start_time = ends the next day
    every_weeks      INTEGER NOT NULL DEFAULT 1,          -- 1 = every week, 2 = every other week …
    starts_on        DATE NOT NULL,
    ends_on          DATE,
    note             TEXT,
    generated_until  DATE,                                -- shifts have been made up to this day
    created_by       UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_tc_patterns_org ON tc_shift_patterns(organization_id);

-- ── Times someone can't work (weekly) ──────────────────────────────────────
CREATE TABLE tc_availability (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    weekday          INTEGER NOT NULL,                    -- 1 = Monday … 7 = Sunday
    start_time       TIME,                                -- both empty = the whole day
    end_time         TIME,
    note             TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_tc_availability_user ON tc_availability(organization_id, user_id);

-- ── Open shifts anyone eligible can pick up ────────────────────────────────
CREATE TABLE tc_open_shifts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    starts_at        TIMESTAMPTZ NOT NULL,
    ends_at          TIMESTAMPTZ NOT NULL,
    note             TEXT,
    role_keys        JSONB NOT NULL DEFAULT '[]'::jsonb,  -- empty = any role can pick it up
    status           VARCHAR(20) NOT NULL DEFAULT 'OPEN', -- OPEN | FILLED | CANCELLED
    source           VARCHAR(20) NOT NULL DEFAULT 'MANUAL', -- MANUAL | TIME_OFF | GIVEAWAY
    released_by      UUID,                                -- whose shift it was (time off / give-away)
    filled_by        UUID,
    shift_id         UUID,                                -- the shift made when it was filled
    created_by       UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT tc_open_end_after_start CHECK (ends_at > starts_at)
);
CREATE INDEX idx_tc_open_org_start ON tc_open_shifts(organization_id, starts_at);

-- ── Requests to pick up an open shift or take over someone's shift ─────────
CREATE TABLE tc_shift_trades (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    kind             VARCHAR(20) NOT NULL,                -- PICKUP (open shift) | GIVEAWAY (someone's shift)
    open_shift_id    UUID,
    shift_id         UUID,
    from_user_id     UUID,                                -- giving the shift away
    to_user_id       UUID,                                -- taking it (null = offered to anyone)
    status           VARCHAR(20) NOT NULL,                -- OFFERED | PENDING | APPROVED | DENIED | CANCELLED
    problems         JSONB NOT NULL DEFAULT '[]'::jsonb,  -- why it needs a manager
    note             TEXT,
    decided_by       UUID,
    decided_by_name  VARCHAR(255),
    decided_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_tc_trades_org ON tc_shift_trades(organization_id, status);

-- ── Settings ───────────────────────────────────────────────────────────────
ALTER TABLE tc_settings
    ADD COLUMN schedule_weeks_ahead     INTEGER NOT NULL DEFAULT 2,     -- how far ahead patterns fill the schedule
    ADD COLUMN publish_pattern_shifts   BOOLEAN NOT NULL DEFAULT TRUE,  -- pattern shifts go out right away (else drafts)
    ADD COLUMN auto_approve_trades      BOOLEAN NOT NULL DEFAULT TRUE,  -- pick-ups and give-aways that pass every check
    ADD COLUMN open_shift_on_time_off   BOOLEAN NOT NULL DEFAULT TRUE,  -- approved time off turns the shift into an open shift
    ADD COLUMN min_rest_hours           INTEGER,                        -- least hours between two shifts; null = no check
    ADD COLUMN appointments_per_staff   INTEGER;                        -- staffing rule: one person per this many appointments
