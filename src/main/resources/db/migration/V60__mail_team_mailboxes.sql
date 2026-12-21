-- Inbox phase 3: shared team mailboxes (for example info@ or referrals@ the practice).
-- An owner or admin signs in to the shared address once; that sign-in is a cal_connections row with
-- purpose TEAM. It asks for mail only (no calendar), and calendar code never reads TEAM rows.
-- user_id on a TEAM connection is the person who connected it (kept for the audit trail).
ALTER TABLE cal_connections ADD COLUMN purpose VARCHAR(10) NOT NULL DEFAULT 'USER';
ALTER TABLE cal_connections DROP CONSTRAINT uq_cal_connections_user;
-- One own account per person and provider, as before.
CREATE UNIQUE INDEX uq_cal_connections_user ON cal_connections(organization_id, user_id, provider) WHERE purpose = 'USER';
-- One team mailbox per shared account in a practice.
CREATE UNIQUE INDEX uq_cal_connections_team ON cal_connections(organization_id, provider, account_subject) WHERE purpose = 'TEAM';

-- Team mailboxes and their messages belong to no single person: user_id is NULL, and access comes from the
-- member list. Personal mail keeps user_id, so "my mail" queries never see team mail.
ALTER TABLE mail_mailboxes ALTER COLUMN user_id DROP NOT NULL;
ALTER TABLE mail_mailboxes ADD COLUMN team BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE mail_mailboxes ADD COLUMN name VARCHAR(120);

CREATE TABLE mail_mailbox_members (
    mailbox_id UUID NOT NULL REFERENCES mail_mailboxes(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    added_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (mailbox_id, user_id)
);
CREATE INDEX idx_mail_mailbox_members_user ON mail_mailbox_members(organization_id, user_id);

ALTER TABLE mail_messages ALTER COLUMN user_id DROP NOT NULL;
-- Who on the team is handling the email, and whether it is done (team mailboxes only).
ALTER TABLE mail_messages ADD COLUMN assigned_user_id UUID REFERENCES users(id) ON DELETE SET NULL;
ALTER TABLE mail_messages ADD COLUMN assigned_at TIMESTAMPTZ;
ALTER TABLE mail_messages ADD COLUMN done BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE mail_messages ADD COLUMN done_at TIMESTAMPTZ;
ALTER TABLE mail_messages ADD COLUMN done_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL;
CREATE INDEX idx_mail_messages_assigned ON mail_messages(organization_id, assigned_user_id) WHERE done = FALSE;
