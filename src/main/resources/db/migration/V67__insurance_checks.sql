-- Insurance checks and authorization tracking (Referral plan, Phase 5).

-- 1. Authorization: dates and visits, next to the number and end date that were already there.
ALTER TABLE crm_referrals
    ADD COLUMN authorization_requested_on DATE,
    ADD COLUMN authorization_starts_on    DATE,
    ADD COLUMN authorization_visits       INT CHECK (authorization_visits > 0),
    ADD COLUMN authorization_visits_used  INT NOT NULL DEFAULT 0 CHECK (authorization_visits_used >= 0);
-- authorization_status may now also be DENIED

-- 2. What a check needs besides the fields on the patient: the insurer's ID, whose insurance it is, and a second insurance.
-- The first insurance keeps its name, plan, member ID and group on crm_patients.
CREATE TABLE crm_patient_insurance (
    patient_id        UUID NOT NULL REFERENCES crm_patients(id) ON DELETE CASCADE,
    coverage_rank     VARCHAR(10) NOT NULL CHECK (coverage_rank IN ('PRIMARY', 'SECONDARY')),
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    payer_name        VARCHAR(150) NOT NULL,
    payer_id          VARCHAR(80),
    plan_name         VARCHAR(150),
    member_id         VARCHAR(100),
    group_number      VARCHAR(100),
    holder            VARCHAR(10) NOT NULL DEFAULT 'SELF' CHECK (holder IN ('SELF', 'SPOUSE', 'PARENT', 'OTHER')),
    holder_first_name VARCHAR(100),
    holder_last_name  VARCHAR(100),
    holder_birth_date DATE,
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (patient_id, coverage_rank)
);
CREATE INDEX idx_crm_patient_insurance_payer ON crm_patient_insurance (organization_id, LOWER(payer_name));

-- 3. Each practice decides what runs by itself
CREATE TABLE crm_eligibility_settings (
    organization_id UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    npi             VARCHAR(10),
    on_accept       BOOLEAN NOT NULL DEFAULT FALSE,
    before_visit    BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_by_name VARCHAR(255)
);

-- 4. Every check: who asked, when, and what the insurer said
CREATE TABLE crm_eligibility_checks (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    patient_id        UUID NOT NULL REFERENCES crm_patients(id) ON DELETE CASCADE,
    referral_id       UUID REFERENCES crm_referrals(id) ON DELETE SET NULL,
    coverage_rank     VARCHAR(10) NOT NULL CHECK (coverage_rank IN ('PRIMARY', 'SECONDARY')),
    reason            VARCHAR(20) NOT NULL CHECK (reason IN ('STAFF', 'ACCEPTED', 'BEFORE_VISIT')),
    status            VARCHAR(10) NOT NULL CHECK (status IN ('QUEUED', 'CHECKING', 'DONE')),
    outcome           VARCHAR(20) CHECK (outcome IN ('ACTIVE', 'INACTIVE', 'UNCONFIRMED')),
    payer_name        VARCHAR(150),
    payer_id          VARCHAR(80),
    member_id         VARCHAR(100),
    visit_on          DATE,
    -- Plan, copay and deductible, encrypted
    summary_enc       TEXT,
    error_code        VARCHAR(20),
    error_text        VARCHAR(500),
    attempts          INT NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    started_at        TIMESTAMPTZ,
    finished_at       TIMESTAMPTZ,
    test_mode         BOOLEAN NOT NULL DEFAULT FALSE,
    requested_by      UUID REFERENCES users(id) ON DELETE SET NULL,
    requested_by_name VARCHAR(255),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_eligibility_patient ON crm_eligibility_checks (patient_id, created_at DESC);
CREATE INDEX idx_crm_eligibility_referral ON crm_eligibility_checks (referral_id);
CREATE INDEX idx_crm_eligibility_org ON crm_eligibility_checks (organization_id, created_at);
CREATE INDEX idx_crm_eligibility_queue ON crm_eligibility_checks (next_attempt_at) WHERE status <> 'DONE';
-- One running check per insurance, so two clicks don't pay twice
CREATE UNIQUE INDEX uq_crm_eligibility_running ON crm_eligibility_checks (patient_id, coverage_rank) WHERE status <> 'DONE';
