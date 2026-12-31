-- Prior authorization through Availity, sandbox only: made-up patients go out and made-up answers come back.
-- Nothing here changes the referral's own authorization.
CREATE TABLE crm_prior_auth_tests (
    id                UUID PRIMARY KEY,
    organization_id   UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    referral_id       UUID NOT NULL REFERENCES crm_referrals(id) ON DELETE CASCADE,
    -- Which of Availity's sandbox stories
    story             VARCHAR(10) NOT NULL CHECK (story IN ('MRI', 'KNEE', 'VISIT')),
    status            VARCHAR(12) NOT NULL CHECK (status IN ('NEEDED', 'NOT_NEEDED', 'NOT_COVERED', 'QUESTIONS', 'PENDING', 'APPROVED', 'PARTIAL', 'DENIED', 'UNCLEAR')),
    -- What the insurer said, in its own words
    message           VARCHAR(1000),
    -- The insurer's questions as JSON
    questions         TEXT,
    -- Typed by staff, so encrypted
    answers_enc       TEXT,
    auth_number       VARCHAR(100),
    submitted_at      TIMESTAMPTZ,
    requested_by_name VARCHAR(255),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_prior_auth_tests_referral ON crm_prior_auth_tests (referral_id, created_at DESC);
CREATE INDEX idx_crm_prior_auth_tests_org ON crm_prior_auth_tests (organization_id);
