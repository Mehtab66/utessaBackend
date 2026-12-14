-- Two-step sign-in: a code from an authenticator app (TOTP, RFC 6238) after the password,
-- with one-time backup codes for when the phone is not at hand.

ALTER TABLE users
    -- Encrypted authenticator key, set once the person confirms a first code
    ADD COLUMN totp_secret_enc TEXT,
    -- Key shown during setup, before it is confirmed
    ADD COLUMN totp_pending_enc TEXT,
    ADD COLUMN totp_enabled_at TIMESTAMPTZ,
    -- Last 30-second step that was accepted, so the same code can't be used twice
    ADD COLUMN totp_last_step BIGINT;

CREATE TABLE user_backup_codes (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    code_hash   VARCHAR(100) NOT NULL,
    used_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_user_backup_codes_user ON user_backup_codes (user_id);

-- The step between "password right" and "code right": a short-lived, single-use ticket.
CREATE TABLE two_step_challenges (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash  VARCHAR(100) NOT NULL UNIQUE,
    attempts    INT NOT NULL DEFAULT 0,
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_two_step_challenges_user ON two_step_challenges (user_id);
