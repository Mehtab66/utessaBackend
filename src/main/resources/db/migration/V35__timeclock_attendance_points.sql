-- Phase 4: attendance points that keep themselves. Late clock-ins, early leaves, no-shows and missed
-- clock-outs add points on their own; points fall off after a while, clean stretches earn points back,
-- and crossing a step (coaching, written warning, ...) alerts the manager and the person.

ALTER TABLE tc_settings
    ADD COLUMN attendance_enabled        BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN attendance_since          DATE,                               -- points are only counted from this day on
    ADD COLUMN late_points               NUMERIC(4,2) NOT NULL DEFAULT 0.5,
    ADD COLUMN left_early_points         NUMERIC(4,2) NOT NULL DEFAULT 0.5,
    ADD COLUMN no_show_points            NUMERIC(4,2) NOT NULL DEFAULT 2,
    ADD COLUMN missed_punch_points       NUMERIC(4,2) NOT NULL DEFAULT 0.25,
    ADD COLUMN points_expire_days        INTEGER NOT NULL DEFAULT 90,        -- a point stops counting after this many days
    ADD COLUMN earn_back_days            INTEGER DEFAULT 30,                 -- clean days needed to earn points back; null = off
    ADD COLUMN earn_back_points          NUMERIC(4,2) NOT NULL DEFAULT 0.5,
    ADD COLUMN attendance_tell_staff     BOOLEAN NOT NULL DEFAULT TRUE,      -- the person is alerted when they reach a step
    ADD COLUMN attendance_steps          JSONB NOT NULL DEFAULT
        '[{"points":3,"label":"Coaching talk"},{"points":5,"label":"Written warning"},{"points":7,"label":"Final warning"}]'::jsonb;

-- Count from today for practices that already exist: no points for the past.
UPDATE tc_settings SET attendance_since = CURRENT_DATE WHERE attendance_since IS NULL;

CREATE TABLE tc_attendance_events (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id           UUID NOT NULL,
    occurred_on       DATE NOT NULL,
    kind              VARCHAR(20) NOT NULL,                 -- LATE | LEFT_EARLY | NO_SHOW | MISSED_PUNCH | MANUAL | EARN_BACK
    points            NUMERIC(5,2) NOT NULL,                -- negative for EARN_BACK
    minutes           INTEGER,                              -- how late / how early
    shift_id          UUID,
    entry_id          UUID,
    ref_key           VARCHAR(120),                         -- one automatic point per thing
    note              TEXT,
    automatic         BOOLEAN NOT NULL DEFAULT TRUE,
    created_by_name   VARCHAR(255),
    excused           BOOLEAN NOT NULL DEFAULT FALSE,
    excused_by        UUID,
    excused_by_name   VARCHAR(255),
    excused_at        TIMESTAMPTZ,
    excuse_note       TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_tc_att_ref UNIQUE (organization_id, ref_key)
);
CREATE INDEX idx_tc_att_user ON tc_attendance_events(organization_id, user_id, occurred_on);

-- A step someone reached (kept as a record for HR; the person can acknowledge it)
CREATE TABLE tc_attendance_notices (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id           UUID NOT NULL,
    step_points       NUMERIC(5,2) NOT NULL,
    label             VARCHAR(100) NOT NULL,
    points_at         NUMERIC(6,2) NOT NULL,                -- their points when they reached it
    cleared_at        TIMESTAMPTZ,                          -- points fell below the step again
    acknowledged_at   TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_tc_att_notice_user ON tc_attendance_notices(organization_id, user_id);
