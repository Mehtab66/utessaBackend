-- Marketing module (mkt): consent ledger, opt-outs, audiences, templates, campaigns and every
-- outbound marketing message, review requests, referring-provider outreach, automations,
-- social post planner and an audit trail.
--
-- Healthcare rules this schema supports:
--   HIPAA     marketing to patients needs a recorded authorization (purpose MARKETING); care
--             messages (reminders, recalls) do not. Every change is written to mkt_audit.
--   TCPA      written consent for marketing texts, opt-out by any reasonable words, quiet hours.
--   CAN-SPAM  physical address + unsubscribe link on every email (mkt_settings, mkt_sends.token).

-- ── Practice marketing settings (one row per practice) ─────────────────────
CREATE TABLE mkt_settings (
    organization_id     UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    sender_name         VARCHAR(150),                 -- "From" name and text prefix
    reply_to_email      VARCHAR(255),
    street              VARCHAR(255),                 -- CAN-SPAM physical address
    city                VARCHAR(100),
    state               VARCHAR(50),
    zip                 VARCHAR(20),
    timezone            VARCHAR(60)  NOT NULL DEFAULT 'America/New_York',
    quiet_start_hour    INTEGER      NOT NULL DEFAULT 8,   -- texts only between these hours,
    quiet_end_hour      INTEGER      NOT NULL DEFAULT 21,  -- in the patient's local time
    review_url          VARCHAR(500),                 -- public review page (Google etc.)
    sms_help_text       VARCHAR(320),                 -- auto reply to HELP
    consent_text_sms    TEXT,                         -- wording patients agree to for marketing texts
    consent_text_email  TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_mkt_quiet_hours CHECK (quiet_start_hour BETWEEN 0 AND 23 AND quiet_end_hour BETWEEN 1 AND 24
        AND quiet_start_hour < quiet_end_hour)
);

-- ── Consent ledger: append-only history per patient, channel and purpose ───
-- Current state = newest row for (patient, channel, purpose).
CREATE TABLE mkt_consents (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    patient_id        UUID NOT NULL REFERENCES crm_patients(id) ON DELETE CASCADE,
    channel           VARCHAR(10)  NOT NULL,   -- SMS | EMAIL | CALL
    purpose           VARCHAR(12)  NOT NULL,   -- CARE | MARKETING
    status            VARCHAR(10)  NOT NULL,   -- GRANTED | REVOKED
    source            VARCHAR(20)  NOT NULL,   -- STAFF | PAPER_FORM | WEB_FORM | SMS_KEYWORD | EMAIL_LINK | PATIENT
    contact           VARCHAR(255),            -- phone / email the consent covers, when known
    wording           TEXT,                    -- exact words the patient agreed to
    evidence          TEXT,                    -- e.g. "Signed intake form 3/2", "Replied STOP"
    recorded_by       UUID,
    recorded_by_name  VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_mkt_consent_channel CHECK (channel IN ('SMS', 'EMAIL', 'CALL')),
    CONSTRAINT ck_mkt_consent_purpose CHECK (purpose IN ('CARE', 'MARKETING')),
    CONSTRAINT ck_mkt_consent_status CHECK (status IN ('GRANTED', 'REVOKED'))
);
CREATE INDEX idx_mkt_consents_patient ON mkt_consents (organization_id, patient_id, channel, purpose, created_at DESC);

-- ── Do-not-send list: any phone or email that opted out (patient or not) ───
CREATE TABLE mkt_suppressions (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    channel           VARCHAR(10)  NOT NULL,   -- SMS | EMAIL
    contact           VARCHAR(255) NOT NULL,   -- normalized phone digits or lower-case email
    scope             VARCHAR(12)  NOT NULL DEFAULT 'ALL',  -- ALL | MARKETING
    reason            VARCHAR(255) NOT NULL,
    source            VARCHAR(20)  NOT NULL,   -- SMS_KEYWORD | EMAIL_LINK | STAFF | BOUNCE
    patient_id        UUID REFERENCES crm_patients(id) ON DELETE SET NULL,
    created_by        UUID,
    created_by_name   VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_mkt_suppression UNIQUE (organization_id, channel, contact),
    CONSTRAINT ck_mkt_supp_scope CHECK (scope IN ('ALL', 'MARKETING'))
);

-- ── Saved audiences (filters over CRM leads / patients) ────────────────────
CREATE TABLE mkt_audiences (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name              VARCHAR(150) NOT NULL,
    description       VARCHAR(500),
    filters           TEXT NOT NULL DEFAULT '{}',   -- JSON
    created_by        UUID,
    created_by_name   VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ── Message templates ──────────────────────────────────────────────────────
CREATE TABLE mkt_templates (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name              VARCHAR(150) NOT NULL,
    channel           VARCHAR(10)  NOT NULL,
    purpose           VARCHAR(12)  NOT NULL,
    subject           VARCHAR(255),
    body              TEXT NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ── Campaigns ──────────────────────────────────────────────────────────────
CREATE TABLE mkt_campaigns (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name               VARCHAR(150) NOT NULL,
    channel            VARCHAR(10)  NOT NULL,          -- SMS | EMAIL
    purpose            VARCHAR(12)  NOT NULL,          -- CARE | MARKETING
    audience_id        UUID REFERENCES mkt_audiences(id) ON DELETE SET NULL,
    subject            VARCHAR(255),
    body               TEXT NOT NULL DEFAULT '',
    status             VARCHAR(12)  NOT NULL DEFAULT 'DRAFT',  -- DRAFT | SCHEDULED | SENDING | SENT | CANCELLED
    scheduled_at       TIMESTAMPTZ,
    sent_at            TIMESTAMPTZ,
    attribution_days   INTEGER NOT NULL DEFAULT 30,
    created_by         UUID,
    created_by_name    VARCHAR(150),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_mkt_campaign_channel CHECK (channel IN ('SMS', 'EMAIL')),
    CONSTRAINT ck_mkt_campaign_purpose CHECK (purpose IN ('CARE', 'MARKETING'))
);
CREATE INDEX idx_mkt_campaigns_org ON mkt_campaigns (organization_id, created_at DESC);

-- ── Every outbound marketing message (campaign, automation or review request) ─
CREATE TABLE mkt_sends (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    source_type        VARCHAR(12)  NOT NULL,          -- CAMPAIGN | AUTOMATION | REVIEW | SYSTEM
    source_id          UUID,
    patient_id         UUID REFERENCES crm_patients(id) ON DELETE SET NULL,
    channel            VARCHAR(10)  NOT NULL,
    purpose            VARCHAR(12)  NOT NULL,
    contact            VARCHAR(255),
    status             VARCHAR(12)  NOT NULL,          -- PENDING | DEFERRED | SENT | QUEUED | SKIPPED | FAILED
    skip_reason        VARCHAR(255),
    token              VARCHAR(64)  NOT NULL,          -- unsubscribe / preferences link
    subject            VARCHAR(255),
    body               TEXT,
    error              VARCHAR(500),
    phone_message_id   UUID,
    send_after         TIMESTAMPTZ,                    -- quiet hours: wait until then
    sent_at            TIMESTAMPTZ,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_mkt_sends_token UNIQUE (token)
);
CREATE INDEX idx_mkt_sends_source ON mkt_sends (organization_id, source_type, source_id);
CREATE INDEX idx_mkt_sends_patient ON mkt_sends (organization_id, patient_id);
CREATE INDEX idx_mkt_sends_due ON mkt_sends (status, send_after);

-- ── Inbound text keywords already handled (STOP, HELP, START …) ────────────
CREATE TABLE mkt_keyword_events (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    message_id        UUID NOT NULL,
    phone             VARCHAR(50),
    keyword           VARCHAR(20),     -- null when the text was not a keyword
    action            VARCHAR(20) NOT NULL,   -- OPT_OUT | OPT_IN | HELP | NONE
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_mkt_keyword_message UNIQUE (message_id)
);

-- ── Review requests (no review gating: everyone gets the public link) ──────
CREATE TABLE mkt_review_requests (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    patient_id        UUID NOT NULL REFERENCES crm_patients(id) ON DELETE CASCADE,
    appointment_id    UUID,
    send_id           UUID REFERENCES mkt_sends(id) ON DELETE SET NULL,
    channel           VARCHAR(10) NOT NULL,
    token             VARCHAR(64) NOT NULL,
    status            VARCHAR(12) NOT NULL,      -- SENT | QUEUED | SKIPPED | FAILED
    skip_reason       VARCHAR(255),
    rating            INTEGER,
    feedback          TEXT,
    rated_at          TIMESTAMPTZ,
    clicked_review_at TIMESTAMPTZ,
    follow_up         VARCHAR(10) NOT NULL DEFAULT 'NONE',   -- NONE | OPEN | DONE
    follow_up_note    TEXT,
    created_by        UUID,
    created_by_name   VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_mkt_review_token UNIQUE (token),
    CONSTRAINT ck_mkt_review_rating CHECK (rating IS NULL OR rating BETWEEN 1 AND 5)
);
CREATE INDEX idx_mkt_reviews_org ON mkt_review_requests (organization_id, created_at DESC);

-- ── Referring-provider outreach ────────────────────────────────────────────
CREATE TABLE mkt_provider_leads (
    id                   UUID PRIMARY KEY,
    organization_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    npi                  VARCHAR(20),
    name                 VARCHAR(255) NOT NULL,
    credential           VARCHAR(50),
    specialty            VARCHAR(200),
    organization_name    VARCHAR(255),
    phone                VARCHAR(50),
    fax                  VARCHAR(50),
    email                VARCHAR(255),
    street               VARCHAR(255),
    city                 VARCHAR(100),
    state                VARCHAR(50),
    zip                  VARCHAR(20),
    stage                VARCHAR(20) NOT NULL DEFAULT 'NEW',  -- NEW | CONTACTED | MEETING | REFERRING | NOT_INTERESTED
    owner_user_id        UUID,
    owner_name           VARCHAR(150),
    next_step            VARCHAR(255),
    next_step_date       DATE,
    last_touch_at        TIMESTAMPTZ,
    referral_partner_id  UUID REFERENCES crm_referral_partners(id) ON DELETE SET NULL,
    notes                TEXT,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX uq_mkt_provider_npi ON mkt_provider_leads (organization_id, npi) WHERE npi IS NOT NULL;

CREATE TABLE mkt_provider_touches (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    lead_id           UUID NOT NULL REFERENCES mkt_provider_leads(id) ON DELETE CASCADE,
    kind              VARCHAR(10) NOT NULL,   -- CALL | EMAIL | VISIT | FAX | NOTE
    note              TEXT,
    actor_user_id     UUID,
    actor_name        VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_mkt_touches_lead ON mkt_provider_touches (lead_id, created_at DESC);

-- ── Automations: one message when a rule matches ───────────────────────────
CREATE TABLE mkt_automations (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name              VARCHAR(150) NOT NULL,
    trigger_type      VARCHAR(20)  NOT NULL,  -- LEAD_NOT_BOOKED | NO_VISIT | BIRTHDAY | AFTER_VISIT
    trigger_days      INTEGER      NOT NULL DEFAULT 3,
    action            VARCHAR(12)  NOT NULL DEFAULT 'MESSAGE',  -- MESSAGE | REVIEW
    channel           VARCHAR(10)  NOT NULL,
    purpose           VARCHAR(12)  NOT NULL,
    subject           VARCHAR(255),
    body              TEXT NOT NULL DEFAULT '',
    active            BOOLEAN NOT NULL DEFAULT FALSE,
    last_run_at       TIMESTAMPTZ,
    created_by        UUID,
    created_by_name   VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE mkt_automation_runs (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    automation_id     UUID NOT NULL REFERENCES mkt_automations(id) ON DELETE CASCADE,
    patient_id        UUID NOT NULL REFERENCES crm_patients(id) ON DELETE CASCADE,
    run_key           VARCHAR(80) NOT NULL,   -- one message per patient per key (e.g. birthday year)
    send_id           UUID,
    status            VARCHAR(12) NOT NULL,
    skip_reason       VARCHAR(255),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_mkt_automation_run UNIQUE (automation_id, patient_id, run_key)
);

-- ── Social post planner ────────────────────────────────────────────────────
CREATE TABLE mkt_social_posts (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    body              TEXT NOT NULL,
    networks          VARCHAR(100) NOT NULL DEFAULT '',  -- comma list: FACEBOOK,INSTAGRAM,GOOGLE,LINKEDIN
    status            VARCHAR(12)  NOT NULL DEFAULT 'DRAFT',  -- DRAFT | SCHEDULED | POSTED
    scheduled_for     TIMESTAMPTZ,
    posted_at         TIMESTAMPTZ,
    posted_url        VARCHAR(500),
    patient_photo_release BOOLEAN NOT NULL DEFAULT FALSE, -- signed release on file when a patient appears
    created_by        UUID,
    created_by_name   VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ── Audit trail ────────────────────────────────────────────────────────────
CREATE TABLE mkt_audit (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    action            VARCHAR(40)  NOT NULL,
    entity_type       VARCHAR(30),
    entity_id         UUID,
    patient_id        UUID,
    detail            TEXT,
    actor_user_id     UUID,
    actor_name        VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_mkt_audit_org ON mkt_audit (organization_id, created_at DESC);

-- Consent history and the audit trail can be added to, never changed.
CREATE OR REPLACE FUNCTION mkt_block_update() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% rows cannot be changed; add a new row instead', TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_mkt_consents_no_update BEFORE UPDATE ON mkt_consents
    FOR EACH ROW EXECUTE FUNCTION mkt_block_update();
CREATE TRIGGER trg_mkt_audit_no_update BEFORE UPDATE ON mkt_audit
    FOR EACH ROW EXECUTE FUNCTION mkt_block_update();
