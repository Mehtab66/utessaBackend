-- The practice's legal groups (one tax ID each) and the offices where providers work.
CREATE TABLE ops_groups (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name             VARCHAR(200) NOT NULL,
    vals             JSONB NOT NULL DEFAULT '{}',
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX uq_ops_groups_name ON ops_groups (organization_id, LOWER(name));

CREATE TABLE ops_locations (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    group_id         UUID REFERENCES ops_groups(id),
    name             VARCHAR(200) NOT NULL,
    vals             JSONB NOT NULL DEFAULT '{}',
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX uq_ops_locations_name ON ops_locations (organization_id, LOWER(name));
CREATE INDEX idx_ops_locations_group ON ops_locations (group_id);

CREATE TABLE ops_provider_locations (
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    location_id      UUID NOT NULL REFERENCES ops_locations(id),
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    is_primary       BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (staff_id, location_id)
);
CREATE INDEX idx_ops_provider_locations_org ON ops_provider_locations (organization_id, location_id);

-- group_info stays: it holds the group's name, or what was typed before groups existed.
ALTER TABLE ops_payer_enrollments ADD COLUMN group_id UUID REFERENCES ops_groups(id);
CREATE INDEX idx_ops_enrollments_group ON ops_payer_enrollments (group_id);

ALTER TABLE staff_members ADD COLUMN license_state VARCHAR(2);

-- What payers ask about a provider and Utessa did not keep yet. WORK, GAP, REFERENCE, and one DETAILS row each.
CREATE TABLE ops_application_entries (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    kind             VARCHAR(12) NOT NULL,
    vals             JSONB NOT NULL DEFAULT '{}',
    updated_by       VARCHAR(255),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ops_application_entries ON ops_application_entries (organization_id, staff_id, kind);
CREATE UNIQUE INDEX uq_ops_application_details ON ops_application_entries (staff_id) WHERE kind = 'DETAILS';

-- The provider's own disclosure answers, encrypted like files. One draft; confirmed ones are never changed.
CREATE TABLE ops_disclosures (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    question_version INTEGER NOT NULL,
    answers          BYTEA NOT NULL,
    signed_name      VARCHAR(200),
    confirmed_by     UUID,
    confirmed_at     TIMESTAMPTZ,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX uq_ops_disclosures_draft ON ops_disclosures (staff_id) WHERE confirmed_at IS NULL;
CREATE INDEX idx_ops_disclosures_staff ON ops_disclosures (organization_id, staff_id, confirmed_at DESC);

-- Who in the office opened a provider's answers.
CREATE TABLE ops_disclosure_views (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    staff_id         UUID NOT NULL REFERENCES staff_members(id) ON DELETE CASCADE,
    viewed_by        UUID,
    viewer_name      VARCHAR(255),
    viewed_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_ops_disclosure_views ON ops_disclosure_views (organization_id, staff_id, viewed_at DESC);
