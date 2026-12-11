-- Google Calendar / Google Meet, phase 2: read Google events into Utessa (Google -> Utessa sync).
-- Only calendars a person chose to show are copied. Rows are private to the connection's owner.

ALTER TABLE cal_calendars
    ADD COLUMN sync_token        TEXT,
    -- NOT_SYNCED, OK, ERROR
    ADD COLUMN sync_status       VARCHAR(20)  NOT NULL DEFAULT 'NOT_SYNCED',
    ADD COLUMN last_synced_at    TIMESTAMPTZ,
    ADD COLUMN last_sync_error   VARCHAR(500),
    -- consecutive failures, for back-off
    ADD COLUMN sync_failures     INTEGER      NOT NULL DEFAULT 0,
    ADD COLUMN next_sync_after   TIMESTAMPTZ;

-- One row per event (or per occurrence of a repeating event) in a shown calendar.
CREATE TABLE cal_events (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    connection_id        UUID NOT NULL REFERENCES cal_connections(id) ON DELETE CASCADE,
    calendar_id          UUID NOT NULL REFERENCES cal_calendars(id) ON DELETE CASCADE,
    provider_event_id    VARCHAR(1024) NOT NULL,
    ical_uid             VARCHAR(1024),
    -- set on an occurrence of a repeating event: the series' id
    recurring_event_id   VARCHAR(1024),
    original_start_at    TIMESTAMPTZ,
    title                VARCHAR(500),
    description          TEXT,
    location             VARCHAR(1000),
    starts_at            TIMESTAMPTZ NOT NULL,
    ends_at              TIMESTAMPTZ NOT NULL,
    all_day              BOOLEAN     NOT NULL DEFAULT FALSE,
    -- all-day events only: Google's dates (end is exclusive)
    start_date           DATE,
    end_date             DATE,
    time_zone            VARCHAR(64),
    -- confirmed, tentative
    status               VARCHAR(20) NOT NULL DEFAULT 'confirmed',
    -- default, public, private, confidential
    visibility           VARCHAR(20),
    -- opaque (busy) or transparent (free)
    transparency         VARCHAR(20),
    organizer_email      VARCHAR(320),
    organizer_name       VARCHAR(255),
    organizer_self       BOOLEAN     NOT NULL DEFAULT FALSE,
    -- the connected person's own answer when invited: needsAction, accepted, tentative, declined
    my_response          VARCHAR(20),
    html_link            VARCHAR(2000),
    meet_url             VARCHAR(500),
    conference_id        VARCHAR(255),
    etag                 VARCHAR(255),
    provider_updated_at  TIMESTAMPTZ,
    -- GOOGLE (made in Google) or UTESSA (made in Utessa, phase 3)
    origin               VARCHAR(10) NOT NULL DEFAULT 'GOOGLE',
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_cal_events_calendar_event UNIQUE (calendar_id, provider_event_id)
);
CREATE INDEX idx_cal_events_connection_time ON cal_events(connection_id, starts_at, ends_at);
CREATE INDEX idx_cal_events_recurring ON cal_events(calendar_id, recurring_event_id);
CREATE INDEX idx_cal_events_ends ON cal_events(ends_at);

CREATE TABLE cal_event_attendees (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    event_id          UUID NOT NULL REFERENCES cal_events(id) ON DELETE CASCADE,
    email             VARCHAR(320),
    display_name      VARCHAR(255),
    response_status   VARCHAR(20),
    is_optional       BOOLEAN NOT NULL DEFAULT FALSE,
    is_organizer      BOOLEAN NOT NULL DEFAULT FALSE,
    is_self           BOOLEAN NOT NULL DEFAULT FALSE,
    is_resource       BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX idx_cal_event_attendees_event ON cal_event_attendees(event_id);

-- Every sync run, kept 30 days. No event titles are written here.
CREATE TABLE cal_sync_log (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    connection_id    UUID REFERENCES cal_connections(id) ON DELETE CASCADE,
    calendar_id      UUID REFERENCES cal_calendars(id) ON DELETE SET NULL,
    -- IN (Google -> Utessa) or OUT (Utessa -> Google, phase 3)
    direction        VARCHAR(5)   NOT NULL DEFAULT 'IN',
    -- FULL, INCREMENTAL, RESYNC
    action           VARCHAR(30)  NOT NULL,
    -- OK or FAILED
    result           VARCHAR(10)  NOT NULL,
    changed          INTEGER      NOT NULL DEFAULT 0,
    removed          INTEGER      NOT NULL DEFAULT 0,
    error            VARCHAR(500),
    duration_ms      INTEGER,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_cal_sync_log_connection ON cal_sync_log(connection_id, created_at DESC);
CREATE INDEX idx_cal_sync_log_created ON cal_sync_log(created_at);
