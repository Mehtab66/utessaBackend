-- New referral steps (Phase 1). Kept in its own migration: PostgreSQL can't use a new enum value
-- in the same transaction that adds it.
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'DRAFT';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'SENT';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'DELIVERED';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'FAX_FAILED';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'ACCEPTED';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'NEEDS_INFO';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'CONTACTING_PATIENT';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'UNREACHABLE';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'NO_SHOW';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'SEEN';
ALTER TYPE crm_referral_status ADD VALUE IF NOT EXISTS 'REPORT_RECEIVED';
