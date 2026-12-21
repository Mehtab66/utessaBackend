-- Fax inbox (Phase 2): faxes arrive from RingCentral on their own, many scans at once, splitting, sorting.

ALTER TABLE crm_faxes
    -- A scan may come without the sender's number; some senders hide it.
    ALTER COLUMN fax_number DROP NOT NULL,
    -- When it reached the practice (created_at is when Utessa saved it).
    ADD COLUMN received_at    TIMESTAMPTZ,
    ADD COLUMN split_from_id  UUID REFERENCES crm_faxes(id) ON DELETE SET NULL,
    ADD COLUMN closed_reason  VARCHAR(20),         -- WRONG_NUMBER | JUNK | DUPLICATE | OTHER
    ADD COLUMN file_hash      VARCHAR(64);         -- finds the same scan uploaded twice

UPDATE crm_faxes SET received_at = created_at WHERE direction = 'IN';

-- Incoming status: RECEIVED (new) | FILED (done) | NOT_NEEDED | SPLIT (replaced by its parts)

-- RingCentral's message id: two runs or two servers never save the same fax twice.
CREATE UNIQUE INDEX uq_crm_faxes_received ON crm_faxes (organization_id, external_id) WHERE direction = 'IN' AND external_id IS NOT NULL;
CREATE INDEX idx_crm_faxes_hash ON crm_faxes (organization_id, file_hash) WHERE file_hash IS NOT NULL;
CREATE INDEX idx_crm_faxes_split ON crm_faxes (split_from_id) WHERE split_from_id IS NOT NULL;

-- Kept apart from last_sync_at so a problem with faxes never stops calls and texts.
ALTER TABLE crm_rc_connections
    ADD COLUMN last_fax_sync_at  TIMESTAMPTZ,
    ADD COLUMN fax_checked_at    TIMESTAMPTZ,
    ADD COLUMN fax_sync_error    VARCHAR(255);
