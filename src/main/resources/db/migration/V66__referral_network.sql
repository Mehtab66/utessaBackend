-- Referrals between practices that both use Utessa (Referral plan, Phase 4).
-- Each practice keeps its own private referral. A small shared record connects the two.

-- 1. A practice's place in the network. Utessa staff check it before it can send or receive.
CREATE TABLE network_practices (
    organization_id         UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    npi                     VARCHAR(10) NOT NULL,
    -- From the public NPI registry. Never typed by the practice.
    legal_name              VARCHAR(255) NOT NULL,
    registry_phone          VARCHAR(50),
    registry_address        VARCHAR(400),
    -- What other practices see. The practice edits it.
    display_name            VARCHAR(255) NOT NULL,
    specialty               VARCHAR(150),
    services                VARCHAR(1000),
    insurances              VARCHAR(1000),
    phone                   VARCHAR(50),
    fax                     VARCHAR(50),
    street                  VARCHAR(255),
    city                    VARCHAR(100),
    state                   VARCHAR(50),
    zip                     VARCHAR(20),
    accepting_new           BOOLEAN NOT NULL DEFAULT TRUE,
    listed                  BOOLEAN NOT NULL DEFAULT TRUE,
    -- Notices without patient details go here. It is not proof of anything.
    notify_email            VARCHAR(255) NOT NULL,
    owner_user_id           UUID REFERENCES users(id) ON DELETE SET NULL,
    status                  VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'VERIFIED', 'REJECTED')),
    -- Utessa calls the registry's phone number and the practice reads this code out loud
    code_enc                TEXT,
    wrong_codes             INT NOT NULL DEFAULT 0,
    requested_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    verified_at             TIMESTAMPTZ,
    reject_reason           VARCHAR(500),
    terms_version           VARCHAR(20) NOT NULL,
    terms_accepted_at       TIMESTAMPTZ NOT NULL,
    terms_accepted_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    terms_accepted_by_name  VARCHAR(255) NOT NULL,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX uq_network_practices_npi ON network_practices (npi) WHERE status = 'VERIFIED';

-- Who joined, approved, refused or removed a practice, and when
CREATE TABLE network_practice_events (
    id              UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    action          VARCHAR(30) NOT NULL,
    detail          VARCHAR(500),
    actor_name      VARCHAR(255) NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_network_practice_events ON network_practice_events (organization_id, created_at);

-- 2. The shared record: which two referrals belong together. It is never deleted.
CREATE TABLE crm_referral_shares (
    id                   UUID PRIMARY KEY,
    sender_org_id        UUID NOT NULL REFERENCES organizations(id),
    sender_referral_id   UUID NOT NULL UNIQUE REFERENCES crm_referrals(id),
    receiver_org_id      UUID NOT NULL REFERENCES organizations(id),
    receiver_referral_id UUID NOT NULL UNIQUE REFERENCES crm_referrals(id),
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    opened_at            TIMESTAMPTZ,
    opened_by_name       VARCHAR(255),
    -- The receiver got a new patient record and nobody has compared it with the existing ones yet
    check_patient        BOOLEAN NOT NULL DEFAULT FALSE,
    CHECK (sender_org_id <> receiver_org_id)
);
CREATE INDEX idx_crm_referral_shares_receiver ON crm_referral_shares (receiver_org_id, created_at);

-- Files that came from the other practice
ALTER TABLE crm_referral_documents ADD COLUMN share_id UUID REFERENCES crm_referral_shares(id);

-- A secure link whose referral moved into the receiver's own Utessa account
ALTER TABLE crm_referral_links ADD COLUMN moved_at TIMESTAMPTZ;

-- 3. A partner that is a Utessa practice
ALTER TABLE crm_referral_partners ADD COLUMN network_org_id UUID REFERENCES organizations(id) ON DELETE SET NULL;
CREATE UNIQUE INDEX uq_crm_referral_partners_network ON crm_referral_partners (organization_id, network_org_id) WHERE network_org_id IS NOT NULL;

-- 4. Keeps the referral pages without a paid plan (free accounts and practices in the network)
ALTER TABLE organizations ADD COLUMN referrals_free BOOLEAN NOT NULL DEFAULT FALSE;
