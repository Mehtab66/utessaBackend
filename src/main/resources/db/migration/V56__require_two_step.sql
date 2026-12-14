-- Practice setting: everyone must use two-step sign-in. People who haven't set it up can only
-- reach the setup screen until they do.
ALTER TABLE organizations
    ADD COLUMN require_two_step BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN require_two_step_at TIMESTAMPTZ,
    ADD COLUMN require_two_step_by VARCHAR(200);
