-- A practice can use its own Availity account for insurance checks. Availity then bills the practice.
CREATE TABLE crm_availity_accounts (
    organization_id   UUID PRIMARY KEY REFERENCES organizations(id) ON DELETE CASCADE,
    -- TEST: Availity's sandbox with made-up members. LIVE: real patients.
    mode              VARCHAR(4) NOT NULL CHECK (mode IN ('TEST', 'LIVE')),
    -- Both encrypted
    client_id_enc     TEXT NOT NULL,
    client_secret_enc TEXT NOT NULL,
    -- The most real checks in a month, chosen by the practice
    monthly_limit     INT NOT NULL CHECK (monthly_limit > 0),
    connected_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    connected_by_name VARCHAR(255),
    -- Who confirmed the practice's agreement and BAA with Availity. Needed for LIVE.
    agreed_at         TIMESTAMPTZ,
    agreed_by_name    VARCHAR(255),
    CHECK (mode = 'TEST' OR agreed_at IS NOT NULL)
);

-- Whose account a check uses, so nobody pays for another one's checks
ALTER TABLE crm_eligibility_checks ADD COLUMN own_account BOOLEAN NOT NULL DEFAULT FALSE;
