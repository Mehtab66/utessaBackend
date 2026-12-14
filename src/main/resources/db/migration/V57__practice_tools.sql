-- Practice directory: labs, pharmacies, hospitals, payers and other outside contacts the practice
-- adds itself. Staff, providers, vendors and referral partners are read from their own tables.
CREATE TABLE directory_contacts (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    name VARCHAR(200) NOT NULL,
    category VARCHAR(40) NOT NULL,
    contact_name VARCHAR(150),
    phone VARCHAR(50),
    fax VARCHAR(50),
    email VARCHAR(200),
    website VARCHAR(300),
    street VARCHAR(255),
    city VARCHAR(100),
    state VARCHAR(50),
    zip VARCHAR(20),
    hours VARCHAR(200),
    notes TEXT,
    favorite BOOLEAN NOT NULL DEFAULT FALSE,
    created_by UUID,
    created_by_name VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_directory_contacts_org ON directory_contacts(organization_id, name);

-- AI Writer: each person's recent drafts, so they can come back to them. Only the writer sees them.
CREATE TABLE ai_drafts (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind VARCHAR(40) NOT NULL,
    title VARCHAR(200) NOT NULL,
    instructions TEXT,
    body TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_ai_drafts_user ON ai_drafts(user_id, created_at DESC);
