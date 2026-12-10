-- Forgot password: one-time reset links (only a hash of the token is stored).
CREATE TABLE password_reset_tokens (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    token_hash  VARCHAR(64) NOT NULL UNIQUE,
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX ix_password_reset_user ON password_reset_tokens (user_id, created_at);

-- Sessions started before this time are signed out (set when the password is reset).
ALTER TABLE users ADD COLUMN password_changed_at TIMESTAMPTZ;
