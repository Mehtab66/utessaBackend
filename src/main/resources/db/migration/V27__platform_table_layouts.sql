-- Platform admin tables (e.g. the Organizations list) have one set of columns for the whole
-- platform, saved with no practice. Super admins choose them.
ALTER TABLE table_layouts ALTER COLUMN organization_id DROP NOT NULL;
CREATE UNIQUE INDEX uq_table_layouts_platform ON table_layouts (table_key) WHERE organization_id IS NULL;
