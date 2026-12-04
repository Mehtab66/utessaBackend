-- Practice-designed folder layout for the provider and staff profile pages (one per practice per scope)
CREATE TABLE ops_profile_layouts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    scope            VARCHAR(20) NOT NULL,
    layout           JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_by       VARCHAR(200),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_ops_profile_layout UNIQUE (organization_id, scope)
);
