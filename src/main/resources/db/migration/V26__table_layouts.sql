-- Which columns a list table shows, one set per practice and table. Owners and admins choose them;
-- everyone who can open the table sees the same columns. No row = the page's standard columns.
CREATE TABLE table_layouts (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    table_key        VARCHAR(60) NOT NULL,
    columns          JSONB NOT NULL DEFAULT '[]'::jsonb,
    updated_by       UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_table_layouts UNIQUE (organization_id, table_key)
);
