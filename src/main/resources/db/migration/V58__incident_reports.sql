-- Incident reports: patient safety events, falls, needle sticks, privacy breaches, complaints…
-- Anyone in the practice can report; people with the "incidents" permission review and close them.
-- Reports are compliance records, so there is no delete.
CREATE TABLE incident_reports (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    number INT NOT NULL,
    type VARCHAR(40) NOT NULL,
    severity VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'NEW',
    title VARCHAR(200) NOT NULL,
    description TEXT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    discovered_on DATE NOT NULL,
    location VARCHAR(200),
    people_involved TEXT,
    witnesses TEXT,
    immediate_actions TEXT,
    patient_id UUID REFERENCES crm_patients(id) ON DELETE SET NULL,
    anonymous BOOLEAN NOT NULL DEFAULT FALSE,
    reported_by UUID REFERENCES users(id) ON DELETE SET NULL,
    reporter_name VARCHAR(200),
    assigned_to UUID REFERENCES users(id) ON DELETE SET NULL,
    root_cause TEXT,
    corrective_actions TEXT,
    osha_recordable BOOLEAN NOT NULL DEFAULT FALSE,
    hipaa_breach BOOLEAN NOT NULL DEFAULT FALSE,
    people_affected INT,
    closed_at TIMESTAMPTZ,
    closed_by_name VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (organization_id, number)
);
CREATE INDEX idx_incident_reports_org ON incident_reports(organization_id, status, occurred_at DESC);

CREATE TABLE incident_updates (
    id UUID PRIMARY KEY,
    incident_id UUID NOT NULL REFERENCES incident_reports(id) ON DELETE CASCADE,
    kind VARCHAR(20) NOT NULL,
    body TEXT NOT NULL,
    author_id UUID REFERENCES users(id) ON DELETE SET NULL,
    author_name VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_incident_updates_incident ON incident_updates(incident_id, created_at);
