-- Referral workflow (Phase 1): real fax sending, outgoing steps, documents, status history,
-- practice times, the access log and the sign-in limit.

ALTER TABLE crm_referrals
    ADD COLUMN office_name            VARCHAR(255),
    ADD COLUMN office_fax             VARCHAR(50),
    ADD COLUMN member_id              VARCHAR(60),
    ADD COLUMN appointment_at         TIMESTAMPTZ,
    ADD COLUMN appointment_provider   VARCHAR(150),
    ADD COLUMN needs_info             TEXT,
    ADD COLUMN decline_reason         VARCHAR(255),
    ADD COLUMN call_attempts          INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN insurance_status       VARCHAR(20),   -- ACTIVE | INACTIVE | UNCONFIRMED
    ADD COLUMN authorization_status   VARCHAR(20),   -- NOT_NEEDED | REQUESTED | APPROVED
    ADD COLUMN report_reviewer_id     UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN report_reviewer_name   VARCHAR(150),
    ADD COLUMN report_requested_at    TIMESTAMPTZ,
    ADD COLUMN sent_how               VARCHAR(30),   -- null = by fax from Utessa; else PHONE | MAIL | PORTAL | OTHER_FAX | OTHER
    ADD COLUMN copied_from_id         UUID REFERENCES crm_referrals(id) ON DELETE SET NULL,
    ADD COLUMN status_changed_at      TIMESTAMPTZ,
    ADD COLUMN reminded_due_on        DATE;

UPDATE crm_referrals SET status_changed_at = COALESCE(closed_at, updated_at);
-- Old due dates are already shown as late; do not create a reminder task for each of them.
UPDATE crm_referrals SET reminded_due_on = due_on;

-- Every status change with its time and where it came from. First rows: the state on the day of the upgrade.
CREATE TABLE crm_referral_events (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    referral_id      UUID NOT NULL REFERENCES crm_referrals(id) ON DELETE CASCADE,
    from_status      VARCHAR(40),
    to_status        VARCHAR(40) NOT NULL,
    source           VARCHAR(30),                 -- STAFF_CALL | RETURNED_FAX | PATIENT | FAX_REPORT | STAFF | APPOINTMENT | UPGRADE
    actor_user_id    UUID REFERENCES users(id) ON DELETE SET NULL,
    actor_name       VARCHAR(150),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_referral_events ON crm_referral_events (organization_id, referral_id, created_at);

-- Outgoing referrals used the incoming steps before. Utessa never sent them, so open ones go to Draft.
UPDATE crm_referrals SET status = 'DRAFT', status_changed_at = NOW()
 WHERE direction = 'OUTBOUND' AND status IN ('RECEIVED', 'IN_REVIEW', 'INSURANCE_VERIFICATION', 'AUTHORIZATION_PENDING');

INSERT INTO crm_referral_events (id, organization_id, referral_id, to_status, source, actor_name, created_at)
SELECT gen_random_uuid(), organization_id, id, status::text, 'UPGRADE', 'Utessa', status_changed_at FROM crm_referrals;

CREATE TABLE crm_referral_documents (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    referral_id       UUID NOT NULL REFERENCES crm_referrals(id) ON DELETE CASCADE,
    kind              VARCHAR(20) NOT NULL,       -- DOCUMENT | REPORT
    document_type     VARCHAR(80) NOT NULL,
    file_name         VARCHAR(255) NOT NULL,
    content_type      VARCHAR(100) NOT NULL,
    file_size         INTEGER NOT NULL,
    file_data         BYTEA NOT NULL,
    uploaded_by_name  VARCHAR(150),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_referral_documents ON crm_referral_documents (organization_id, referral_id);

-- Business days before a step counts as late. A practice without a row uses the defaults.
CREATE TABLE crm_referral_settings (
    organization_id   UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    answer_days       INTEGER NOT NULL,
    schedule_days     INTEGER NOT NULL,
    report_days       INTEGER NOT NULL,
    new_days          INTEGER NOT NULL,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- ── faxes ──────────────────────────────────────────────────────────────
-- status is now QUEUED | SENDING | DELIVERED | FAILED for outgoing, RECEIVED | FILED for incoming.
ALTER TABLE crm_faxes
    ADD COLUMN referral_id       UUID REFERENCES crm_referrals(id) ON DELETE SET NULL,
    ADD COLUMN purpose           VARCHAR(20),
    ADD COLUMN sender_user_id    UUID REFERENCES users(id) ON DELETE SET NULL,
    ADD COLUMN connection_id     UUID,
    ADD COLUMN external_id       VARCHAR(60),
    ADD COLUMN attempts          INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN next_check_at     TIMESTAMPTZ,
    ADD COLUMN sent_at           TIMESTAMPTZ,
    ADD COLUMN finished_at       TIMESTAMPTZ,
    ADD COLUMN error_text        VARCHAR(255);

-- Until now nothing was ever sent. Never let old queued faxes go out by surprise.
UPDATE crm_faxes SET status = 'FAILED', error_text = 'This fax was never sent. Send it again if it is still needed.'
 WHERE direction = 'OUT' AND status IN ('QUEUED', 'SENT');

CREATE INDEX idx_crm_faxes_outbox ON crm_faxes (next_check_at) WHERE direction = 'OUT' AND status IN ('QUEUED', 'SENDING');
CREATE INDEX idx_crm_faxes_referral ON crm_faxes (referral_id) WHERE referral_id IS NOT NULL;

-- ── access log: who opened, sent or changed patient information ─────────
-- Plain ids without foreign keys to patients or referrals, so a line outlives the record it is about.
CREATE TABLE crm_access_log (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id          UUID,
    user_name        VARCHAR(150),
    action           VARCHAR(20) NOT NULL,        -- VIEW | DOWNLOAD | SEND | CREATE | CHANGE
    record_type      VARCHAR(20) NOT NULL,        -- REFERRAL | DOCUMENT | FAX | PATIENT
    record_id        UUID,
    referral_id      UUID,
    patient_id       UUID,
    detail           VARCHAR(255),
    ip_address       VARCHAR(64),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_access_log_referral ON crm_access_log (organization_id, referral_id, created_at DESC);
CREATE INDEX idx_crm_access_log_patient ON crm_access_log (organization_id, patient_id, created_at DESC);

CREATE FUNCTION crm_access_log_no_update() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'The access log cannot be changed';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_crm_access_log_no_update BEFORE UPDATE ON crm_access_log
    FOR EACH ROW EXECUTE FUNCTION crm_access_log_no_update();

-- ── wrong passwords ────────────────────────────────────────────────────
-- Keyed by a hash of the typed email, so unknown addresses behave the same as real ones.
CREATE TABLE login_failures (
    email_hash  VARCHAR(64) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_login_failures ON login_failures (email_hash, created_at);
