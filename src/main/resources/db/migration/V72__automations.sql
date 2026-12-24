-- Automations: work Utessa does for a practice by itself, with the practice's own switches and wording.

-- Used by every automation of the practice. No row or no time zone = the page asks for one.
CREATE TABLE automation_practice (
    organization_id  UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    time_zone        VARCHAR(64),
    phone            VARCHAR(40),
    address          VARCHAR(300),
    updated_by_name  VARCHAR(200),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- One row per practice and automation. Empty values mean the default.
CREATE TABLE automation_settings (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    automation_key   VARCHAR(40) NOT NULL,
    enabled          BOOLEAN,
    recipients       JSONB,
    texts            JSONB,
    -- The practice's day a daily automation last ran for it, so it runs once a day.
    last_day         DATE,
    updated_by_name  VARCHAR(200),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (organization_id, automation_key)
);

-- What was already said, so nobody hears it twice. Never holds names.
CREATE TABLE automation_marks (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    mark             VARCHAR(300) NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (organization_id, mark)
);

-- Messages under the bell.
CREATE TABLE automation_alerts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    automation_key   VARCHAR(40) NOT NULL,
    title            VARCHAR(255) NOT NULL,
    body             TEXT,
    link             VARCHAR(300),
    urgent           BOOLEAN NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    read_at          TIMESTAMPTZ
);
CREATE INDEX ix_automation_alerts_open ON automation_alerts (organization_id, user_id, created_at DESC) WHERE read_at IS NULL;

-- Emails waiting to go out: 3 tries within an hour. The text is removed when the email is done.
CREATE TABLE automation_emails (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    automation_key   VARCHAR(40) NOT NULL,
    user_id          UUID REFERENCES users(id) ON DELETE CASCADE,
    reminder_id      UUID,
    to_email         VARCHAR(320) NOT NULL,
    from_name        VARCHAR(200) NOT NULL,
    subject          VARCHAR(255) NOT NULL,
    body             TEXT,
    button           VARCHAR(60),
    link             VARCHAR(500),
    status           VARCHAR(12) NOT NULL DEFAULT 'QUEUED',
    attempts         INT NOT NULL DEFAULT 0,
    next_try_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    done_at          TIMESTAMPTZ
);
CREATE INDEX ix_automation_emails_queued ON automation_emails (next_try_at) WHERE status = 'QUEUED';

-- One row per visit, reminder and start time. It is written before sending, so a text never goes out twice.
CREATE TABLE crm_visit_reminders (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    appointment_id   UUID NOT NULL REFERENCES crm_appointments(id) ON DELETE CASCADE,
    kind             VARCHAR(8) NOT NULL,
    starts_at        TIMESTAMPTZ NOT NULL,
    channel          VARCHAR(8) NOT NULL,
    contact          VARCHAR(320),
    status           VARCHAR(12) NOT NULL DEFAULT 'SENDING',
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (appointment_id, kind, starts_at)
);

-- Shown on the visit: "Reminder text sent", "No reminder: no consent".
ALTER TABLE crm_appointments ADD COLUMN reminder_note VARCHAR(200);
