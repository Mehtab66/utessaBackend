-- Steps a practice names itself for incoming referrals (Phase 6). Only its own team sees them; the shared status stays the same.
CREATE TABLE crm_referral_private_steps (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name             VARCHAR(60) NOT NULL,
    due_days         INTEGER,                     -- business days until it counts as late; null = keep the normal date
    position         INTEGER NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_crm_referral_private_steps ON crm_referral_private_steps (organization_id, position);

ALTER TABLE crm_referrals
    ADD COLUMN private_step_id UUID REFERENCES crm_referral_private_steps(id) ON DELETE SET NULL,
    ADD COLUMN private_step    VARCHAR(60);
