-- My profile, self-service: sign-in sessions, sign-in history, profile photo, pronouns and bell settings.

-- One row per sign-in. The session id travels in the login token ("sid"); a session that is
-- ended here is refused on its next request, so a person can sign out other devices.
CREATE TABLE user_sessions (
    id               UUID PRIMARY KEY,
    user_id          UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    organization_id  UUID,
    ip_address       VARCHAR(64),
    user_agent       VARCHAR(400),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at       TIMESTAMPTZ NOT NULL,
    ended_at         TIMESTAMPTZ,
    end_reason       VARCHAR(40)
);

CREATE INDEX idx_user_sessions_user ON user_sessions (user_id, created_at DESC);

-- Sign-in attempts on a person's account (right and wrong password), so they can spot one they don't know.
CREATE TABLE sign_in_events (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    success     BOOLEAN NOT NULL,
    reason      VARCHAR(60),
    ip_address  VARCHAR(64),
    user_agent  VARCHAR(400),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_sign_in_events_user ON sign_in_events (user_id, created_at DESC);

-- Profile photo, kept apart from users so the user row stays small.
CREATE TABLE user_photos (
    user_id       UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    content       BYTEA NOT NULL,
    content_type  VARCHAR(40) NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE users
    ADD COLUMN pronouns VARCHAR(40),
    -- Which groups of alerts show under the bell, e.g. {"projects": false}. Missing = shown.
    ADD COLUMN notify_prefs JSONB NOT NULL DEFAULT '{}'::jsonb;
