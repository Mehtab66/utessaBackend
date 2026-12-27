-- Someone looked at the payer's website and confirmed that Utessa still fills the newest edition of a form.
CREATE TABLE ops_form_checks (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    form_code        VARCHAR(40) NOT NULL,
    edition          VARCHAR(40) NOT NULL,
    checked_by       VARCHAR(255),
    checked_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (organization_id, form_code, edition)
);
