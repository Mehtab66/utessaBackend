-- Jobs that use AI: the morning summary, the weekly review and reading a fax again.

-- How often AI jobs asked the AI for a practice, by month. Readings and drafts a person asks for are not counted.
CREATE TABLE ai_job_use (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    month            DATE NOT NULL,
    used             INT NOT NULL DEFAULT 0,
    PRIMARY KEY (organization_id, month)
);

-- A summary or review that is due. The AI can take minutes, so it is asked after the day is claimed, not inside it.
CREATE TABLE automation_drafts (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    automation_key   VARCHAR(40) NOT NULL,
    day              DATE NOT NULL,
    tries            INT NOT NULL DEFAULT 0,
    next_try_at      TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (organization_id, automation_key)
);

-- A person's own choice about the morning summary. No row = on for the owner, off for other managers.
CREATE TABLE automation_people (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    automation_key   VARCHAR(40) NOT NULL,
    enabled          BOOLEAN NOT NULL,
    PRIMARY KEY (organization_id, user_id, automation_key)
);

-- Set when the AI could not read a fax somebody asked it to read. Empty = nothing to say.
ALTER TABLE crm_faxes
    ADD COLUMN ai_status       VARCHAR(10),   -- WAITING | READ | FAILED
    ADD COLUMN ai_tries        INT NOT NULL DEFAULT 0,
    ADD COLUMN ai_next_try_at  TIMESTAMPTZ,
    ADD COLUMN ai_reading      BYTEA;         -- encrypted; removed when the fax is sorted
CREATE INDEX ix_crm_faxes_ai ON crm_faxes (ai_next_try_at) WHERE ai_status IS NOT NULL;
