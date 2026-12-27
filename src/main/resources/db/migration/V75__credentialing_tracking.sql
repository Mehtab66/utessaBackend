-- One provider can have the same payer more than once: another state, practice group or plan.
ALTER TABLE ops_payer_enrollments ADD COLUMN state VARCHAR(2);
ALTER TABLE ops_payer_enrollments ADD COLUMN owner_user_id UUID REFERENCES users(id) ON DELETE SET NULL;
ALTER TABLE ops_payer_enrollments DROP CONSTRAINT uq_ops_enrollment;
CREATE UNIQUE INDEX uq_ops_enrollment ON ops_payer_enrollments (
    staff_id, payer_id, COALESCE(state, ''), LOWER(COALESCE(group_info, '')), LOWER(COALESCE(products, '')));

-- Who changed a license, DEA, NPI, CAQH or board detail. DEA numbers are saved masked.
CREATE TABLE ops_credential_changes (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    field            VARCHAR(200) NOT NULL,
    old_value        TEXT,
    new_value        TEXT,
    changed_by       VARCHAR(255),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ops_cred_changes_staff ON ops_credential_changes(organization_id, staff_id, created_at);

-- CMS moved the reassignment form 855R into 855I. Only our own starting text changes, never what a practice typed.
UPDATE ops_payers SET method = 'PECOS (CMS-855I)' WHERE method = 'PECOS (CMS-855I / 855R)';
