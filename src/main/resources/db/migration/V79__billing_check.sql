-- "Can we bill this visit?": an appointment knows its real provider, and a practice remembers what an insurance name means.
ALTER TABLE crm_appointments ADD COLUMN provider_id UUID REFERENCES staff_members(id) ON DELETE SET NULL;
CREATE INDEX idx_crm_appointments_provider ON crm_appointments (provider_id) WHERE provider_id IS NOT NULL;

-- Old appointments: only when the name is exactly one provider of the practice. "Dr. Ann Lee" and "Ann Lee, NP" are both Ann Lee.
WITH names AS (
    SELECT id, organization_id, LOWER(BTRIM(REGEXP_REPLACE(REGEXP_REPLACE(SPLIT_PART(provider_name, ',', 1), '^\s*dr\.?\s+', '', 'i'), '\s+', ' ', 'g'))) AS who
    FROM crm_appointments WHERE provider_name IS NOT NULL
), fits AS (
    SELECT n.id, MIN(s.id::text)::uuid AS staff_id
    FROM names n JOIN staff_members s ON s.organization_id = n.organization_id AND s.is_provider
        AND n.who IN (LOWER(REGEXP_REPLACE(BTRIM(CONCAT(s.first_name, ' ', s.last_name)), '\s+', ' ', 'g')),
                      LOWER(REGEXP_REPLACE(BTRIM(CONCAT(NULLIF(BTRIM(s.preferred_name), ''), ' ', s.last_name)), '\s+', ' ', 'g')))
    WHERE n.who LIKE '% %'
    GROUP BY n.id HAVING COUNT(DISTINCT s.id) = 1
)
UPDATE crm_appointments a SET provider_id = f.staff_id FROM fits f WHERE f.id = a.id;

-- What a person said an insurance name means. payer_id NULL: not one of our payers.
CREATE TABLE ops_payer_names (
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name_key         VARCHAR(150) NOT NULL,
    name             VARCHAR(150) NOT NULL,
    payer_id         UUID REFERENCES ops_payers(id) ON DELETE CASCADE,
    decided_by       VARCHAR(255),
    decided_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (organization_id, name_key)
);
