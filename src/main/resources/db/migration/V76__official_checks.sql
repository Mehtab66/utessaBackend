-- The federal exclusion lists (OIG and SAM.gov), the same for every practice. Replaced as a whole by each new file.
CREATE TABLE exclusion_lists (
    source         VARCHAR(10) PRIMARY KEY,
    list_date      DATE,
    entries        INTEGER NOT NULL DEFAULT 0,
    last_modified  VARCHAR(60),
    loaded_at      TIMESTAMPTZ,
    checked_at     TIMESTAMPTZ,
    error          VARCHAR(300),
    failed_since   TIMESTAMPTZ
);
INSERT INTO exclusion_lists (source) VALUES ('OIG'), ('SAM');

CREATE TABLE exclusion_entries (
    source       VARCHAR(10) NOT NULL REFERENCES exclusion_lists(source),
    entry_key    VARCHAR(36) NOT NULL,
    first_name   TEXT NOT NULL,
    middle_name  TEXT NOT NULL,
    last_name    TEXT NOT NULL,
    last_parts   TEXT[] NOT NULL,
    display_name TEXT NOT NULL,
    npi          VARCHAR(10),
    born_on      DATE,
    city         TEXT,
    state        TEXT,
    agency       TEXT,
    reason       TEXT,
    excluded_on  DATE,
    PRIMARY KEY (source, entry_key)
);
CREATE INDEX idx_exclusion_names ON exclusion_entries USING GIN (last_parts);
CREATE INDEX idx_exclusion_npi ON exclusion_entries (npi) WHERE npi IS NOT NULL;

-- Proof of each check. Checks with the same answer in one month share a row: first_checked_at to checked_at.
CREATE TABLE ops_checks (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    source           VARCHAR(20) NOT NULL,
    result           VARCHAR(20) NOT NULL,
    note             TEXT,
    list_date        DATE,
    person_key       VARCHAR(36),
    first_checked_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    checked_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    checked_by       VARCHAR(255)
);
CREATE INDEX idx_ops_checks_staff ON ops_checks (organization_id, staff_id, source, checked_at DESC);

-- What a check found, until a person decides. OPEN, CLEARED (not a problem), CONFIRMED, GONE (no longer found).
CREATE TABLE ops_check_findings (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    source           VARCHAR(20) NOT NULL,
    finding_key      VARCHAR(36) NOT NULL,
    title            VARCHAR(300) NOT NULL,
    details          TEXT,
    status           VARCHAR(12) NOT NULL DEFAULT 'OPEN',
    reason           TEXT,
    reviewed_by      VARCHAR(255),
    reviewed_at      TIMESTAMPTZ,
    first_seen_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_ops_check_finding UNIQUE (staff_id, source, finding_key)
);
CREATE INDEX idx_ops_check_findings_org ON ops_check_findings (organization_id, status);

-- CAQH must be confirmed every 120 days, or 180 days for providers who practice in Illinois.
ALTER TABLE staff_members ADD COLUMN caqh_attested_on DATE;
ALTER TABLE staff_members ADD COLUMN caqh_cycle_days INTEGER NOT NULL DEFAULT 120;
