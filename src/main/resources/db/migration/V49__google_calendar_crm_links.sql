-- Phase 5: meetings linked to CRM records, and the practice's rules for patient meetings.

-- Links live on the organizer's copy of the meeting (the one made in Utessa). A deleted record only removes the link.
ALTER TABLE cal_events
    ADD COLUMN patient_id           UUID REFERENCES crm_patients(id) ON DELETE SET NULL,
    ADD COLUMN opportunity_id       UUID REFERENCES crm_opportunities(id) ON DELETE SET NULL,
    ADD COLUMN referral_id          UUID REFERENCES crm_referrals(id) ON DELETE SET NULL,
    ADD COLUMN appointment_id       UUID REFERENCES crm_appointments(id) ON DELETE SET NULL,
    -- With neutral titles on, Google only sees a neutral title; the real title and details stay here.
    ADD COLUMN private_title        VARCHAR(500),
    ADD COLUMN private_description  TEXT,
    -- How the patient's email invite was allowed: ON_FILE (consent on the record) or AGREED (ticked by staff)
    ADD COLUMN patient_invite       VARCHAR(10);

CREATE INDEX idx_cal_events_patient ON cal_events(patient_id) WHERE patient_id IS NOT NULL;
CREATE INDEX idx_cal_events_opportunity ON cal_events(opportunity_id) WHERE opportunity_id IS NOT NULL;
CREATE INDEX idx_cal_events_referral ON cal_events(referral_id) WHERE referral_id IS NOT NULL;
CREATE INDEX idx_cal_events_appointment ON cal_events(appointment_id) WHERE appointment_id IS NOT NULL;

-- Practice rules for meetings linked to patients (owner/admin).
ALTER TABLE cal_settings
    ADD COLUMN patient_workspace_only  BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN patient_neutral_titles  BOOLEAN NOT NULL DEFAULT TRUE,
    -- The practice confirmed it has signed Google's BAA (Business Associate Agreement); who and when
    ADD COLUMN baa_confirmed_at        TIMESTAMPTZ,
    ADD COLUMN baa_confirmed_by        UUID;
