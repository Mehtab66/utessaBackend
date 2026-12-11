-- Google Calendar / Google Meet, phase 1: per-user Google account connections.
-- One connection per (practice, user, provider). Tokens are AES-GCM encrypted by TokenCipher and never
-- leave the server. The provider column keeps room for Outlook / Zoom later without new tables.

CREATE TABLE cal_connections (
    id                 UUID PRIMARY KEY,
    organization_id    UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id            UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    provider           VARCHAR(20)  NOT NULL DEFAULT 'GOOGLE',
    account_subject    VARCHAR(255),
    account_email      VARCHAR(320),
    account_name       VARCHAR(255),
    -- Google Workspace domain ("hd" claim); NULL for a personal Google account
    hosted_domain      VARCHAR(255),
    scopes             TEXT,
    access_token_enc   TEXT,
    refresh_token_enc  TEXT,
    access_expires_at  TIMESTAMPTZ,
    time_zone          VARCHAR(64),
    -- CONNECTED or NEEDS_RECONNECT (expired / revoked at Google)
    status             VARCHAR(20)  NOT NULL DEFAULT 'CONNECTED',
    last_error         VARCHAR(500),
    connected_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    calendars_read_at  TIMESTAMPTZ,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_cal_connections_user UNIQUE (organization_id, user_id, provider)
);
CREATE INDEX idx_cal_connections_status ON cal_connections(status);

-- The calendars a connected account can see, and which of them the person shows in Utessa.
CREATE TABLE cal_calendars (
    id                    UUID PRIMARY KEY,
    organization_id       UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    connection_id         UUID NOT NULL REFERENCES cal_connections(id) ON DELETE CASCADE,
    provider_calendar_id  VARCHAR(1024) NOT NULL,
    name                  VARCHAR(255)  NOT NULL,
    color                 VARCHAR(20),
    -- owner, writer, reader, freeBusyReader
    access_role           VARCHAR(30)   NOT NULL,
    is_primary            BOOLEAN       NOT NULL DEFAULT FALSE,
    shown                 BOOLEAN       NOT NULL DEFAULT FALSE,
    time_zone             VARCHAR(64),
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_cal_calendars_connection UNIQUE (connection_id, provider_calendar_id)
);
CREATE INDEX idx_cal_calendars_org ON cal_calendars(organization_id);

-- Practice-wide calendar settings (one row per practice; no row = defaults).
CREATE TABLE cal_settings (
    id                  UUID PRIMARY KEY,
    organization_id     UUID NOT NULL UNIQUE REFERENCES organizations(id) ON DELETE CASCADE,
    google_enabled      BOOLEAN NOT NULL DEFAULT TRUE,
    updated_by_user_id  UUID,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Who connected, disconnected or changed calendar settings, and when. Read-only history.
CREATE TABLE cal_audit (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    actor_user_id    UUID,
    actor_name       VARCHAR(150),
    subject_user_id  UUID,
    action           VARCHAR(60)  NOT NULL,
    detail           VARCHAR(500),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_cal_audit_org_time ON cal_audit(organization_id, created_at DESC);
