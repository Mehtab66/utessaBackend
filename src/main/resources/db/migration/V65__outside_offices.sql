-- Outside offices (Phase 3): secure links with one-time codes, messages, the practice's web form.

ALTER TABLE crm_referrals
    ADD COLUMN office_email      VARCHAR(255),
    -- Incoming: when our report was put behind the secure link. The referral closes when the office opens it.
    ADD COLUMN report_shared_at  TIMESTAMPTZ;

-- One office's door to one referral. The token is in the emailed link; a code sent to the same email opens it.
CREATE TABLE crm_referral_links (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    referral_id      UUID REFERENCES crm_referrals(id) ON DELETE CASCADE,
    -- A web form that staff have not turned into a referral yet
    fax_id           UUID REFERENCES crm_faxes(id) ON DELETE CASCADE,
    audience         VARCHAR(10) NOT NULL,          -- RECEIVER (gets our referral) | SENDER (sent us one)
    email            VARCHAR(255) NOT NULL,
    office_name      VARCHAR(255),
    token_hash       VARCHAR(64) NOT NULL UNIQUE,
    token_enc        TEXT NOT NULL,                 -- to write the same link in later emails
    created_by_name  VARCHAR(150),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at       TIMESTAMPTZ NOT NULL,
    revoked_at       TIMESTAMPTZ,
    locked_at        TIMESTAMPTZ,
    wrong_codes      INTEGER NOT NULL DEFAULT 0,
    opened_at        TIMESTAMPTZ,
    last_opened_at   TIMESTAMPTZ,
    last_opened_by   VARCHAR(150),
    email_error      VARCHAR(255),
    CHECK (referral_id IS NOT NULL OR fax_id IS NOT NULL)
);
CREATE UNIQUE INDEX uq_crm_referral_links_active ON crm_referral_links (referral_id) WHERE revoked_at IS NULL AND referral_id IS NOT NULL;
CREATE INDEX idx_crm_referral_links_fax ON crm_referral_links (fax_id) WHERE fax_id IS NOT NULL;

CREATE TABLE crm_referral_link_codes (
    id          UUID PRIMARY KEY,
    link_id     UUID NOT NULL REFERENCES crm_referral_links(id) ON DELETE CASCADE,
    code_hash   VARCHAR(64) NOT NULL,
    wrong       INTEGER NOT NULL DEFAULT 0,
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_referral_link_codes ON crm_referral_link_codes (link_id, created_at DESC);

CREATE TABLE crm_referral_link_sessions (
    id           UUID PRIMARY KEY,
    link_id      UUID NOT NULL REFERENCES crm_referral_links(id) ON DELETE CASCADE,
    token_hash   VARCHAR(64) NOT NULL UNIQUE,
    person_name  VARCHAR(150) NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE crm_referral_messages (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    referral_id      UUID NOT NULL REFERENCES crm_referrals(id) ON DELETE CASCADE,
    from_office      BOOLEAN NOT NULL,
    author_name      VARCHAR(255) NOT NULL,
    body             TEXT NOT NULL,
    read_at          TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_referral_messages ON crm_referral_messages (organization_id, referral_id, created_at);

ALTER TABLE crm_referral_documents
    ADD COLUMN link_id    UUID REFERENCES crm_referral_links(id) ON DELETE SET NULL,  -- uploaded by the outside office
    ADD COLUMN shared_at  TIMESTAMPTZ;                                                -- our report, visible to the sender

-- ── the practice's web form ────────────────────────────────────────────
CREATE TABLE crm_referral_forms (
    organization_id  UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    slug             VARCHAR(90) NOT NULL UNIQUE,
    enabled          BOOLEAN NOT NULL DEFAULT FALSE,
    intro            VARCHAR(500),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- The sender proves their email with a code before anything is accepted
CREATE TABLE crm_form_checks (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    email            VARCHAR(255) NOT NULL,
    code_hash        VARCHAR(64) NOT NULL,
    wrong            INTEGER NOT NULL DEFAULT 0,
    ticket_hash      VARCHAR(64) UNIQUE,
    expires_at       TIMESTAMPTZ NOT NULL,
    used_at          TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_form_checks ON crm_form_checks (organization_id, email, created_at DESC);

ALTER TABLE crm_faxes
    ADD COLUMN source     VARCHAR(20),   -- WEB_FORM; null = fax or scan
    ADD COLUMN form_data  BYTEA;         -- what the sender typed, to fill the referral form

-- How often the public pages may do something. Keys are hashes of an email, link or address.
CREATE TABLE crm_outside_limits (
    key_hash    VARCHAR(64) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_outside_limits ON crm_outside_limits (key_hash, created_at);
