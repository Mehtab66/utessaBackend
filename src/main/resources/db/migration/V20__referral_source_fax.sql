-- A referral created from a received fax keeps a link to that fax, so the original
-- document can be opened from the referral and the fax inbox shows what it became.
ALTER TABLE crm_referrals
    ADD COLUMN source_fax_id UUID REFERENCES crm_faxes(id) ON DELETE SET NULL;

CREATE INDEX idx_crm_referrals_source_fax ON crm_referrals(source_fax_id) WHERE source_fax_id IS NOT NULL;
