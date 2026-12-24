-- Emails that tell a practice owner about modules they do not have. Advertising, so kept apart from work emails.

-- One row. Nothing is sent without a mailing address: the law (CAN-SPAM) requires one in every email.
CREATE TABLE module_suggestion_settings (
    id               INT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    mailing_address  VARCHAR(300),
    paused           BOOLEAN NOT NULL DEFAULT FALSE,
    updated_by_name  VARCHAR(200),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Wording changed by a platform admin, and paused emails. No row = the standard wording.
-- kind: crm | ops | mkt | tc | pm | overview | trial
CREATE TABLE module_suggestion_texts (
    kind             VARCHAR(12) PRIMARY KEY,
    subject          VARCHAR(200),
    body             TEXT,
    -- First line by the module they already have, like {"crm": "You already track ..."}
    first_lines      JSONB,
    paused           BOOLEAN NOT NULL DEFAULT FALSE,
    updated_by_name  VARCHAR(200),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Every suggestion. The row is written before sending, so none goes out twice.
CREATE TABLE module_suggestions (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    kind             VARCHAR(12) NOT NULL,
    email            VARCHAR(320) NOT NULL,   -- lower case
    token            VARCHAR(64) NOT NULL UNIQUE,
    status           VARCHAR(12) NOT NULL DEFAULT 'QUEUED',   -- QUEUED | SENT | FAILED | DROPPED
    attempts         INT NOT NULL DEFAULT 0,
    next_try_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sent_at          TIMESTAMPTZ,
    clicked_at       TIMESTAMPTZ
);
CREATE INDEX ix_module_suggestions_org ON module_suggestions (organization_id, created_at DESC);
CREATE INDEX ix_module_suggestions_email ON module_suggestions (email, created_at DESC);

-- Addresses that get no suggestions, until the person turns them on again.
CREATE TABLE module_suggestion_stops (
    email            VARCHAR(320) PRIMARY KEY,   -- lower case
    reason           VARCHAR(20) NOT NULL,       -- UNSUBSCRIBED | RETURNED
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Somebody at the practice looked at a module they do not have.
CREATE TABLE module_interest (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    module_key       VARCHAR(10) NOT NULL,
    seen_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (organization_id, module_key)
);

-- A credential task keeps "provider:kind:label:date" here, and long labels did not fit in 120.
ALTER TABLE pm_tasks ALTER COLUMN source_key TYPE VARCHAR(500);
