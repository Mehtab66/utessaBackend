-- Inbox phase 1: read each person's own Gmail or Outlook mail and link messages to CRM records.
-- A mailbox rides on the person's Google or Microsoft connection (cal_connections). Disconnecting that account
-- removes the mailbox and every copied message (cascade). Only the mailbox owner can read its messages.
CREATE TABLE mail_mailboxes (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    connection_id UUID NOT NULL UNIQUE REFERENCES cal_connections(id) ON DELETE CASCADE,
    provider VARCHAR(20) NOT NULL,
    account_email VARCHAR(320),
    sync_status VARCHAR(20) NOT NULL DEFAULT 'NOT_SYNCED',
    last_synced_at TIMESTAMPTZ,
    last_sync_error TEXT,
    synced_through TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_mail_mailboxes_user ON mail_mailboxes(organization_id, user_id);

CREATE TABLE mail_messages (
    id UUID PRIMARY KEY,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    mailbox_id UUID NOT NULL REFERENCES mail_mailboxes(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    provider_message_id VARCHAR(255) NOT NULL,
    thread_id VARCHAR(255),
    folder VARCHAR(10) NOT NULL,
    from_email VARCHAR(320),
    from_name VARCHAR(255),
    to_list TEXT,
    cc_list TEXT,
    subject VARCHAR(500),
    snippet VARCHAR(500),
    body_text TEXT,
    sent_at TIMESTAMPTZ NOT NULL,
    is_read BOOLEAN NOT NULL DEFAULT FALSE,
    has_attachments BOOLEAN NOT NULL DEFAULT FALSE,
    link_type VARCHAR(20),
    link_id UUID,
    link_name VARCHAR(255),
    link_email VARCHAR(320),
    link_manual BOOLEAN NOT NULL DEFAULT FALSE,
    activity_id UUID REFERENCES crm_activities(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (mailbox_id, provider_message_id)
);
CREATE INDEX idx_mail_messages_box ON mail_messages(mailbox_id, folder, sent_at DESC);
CREATE INDEX idx_mail_messages_user ON mail_messages(organization_id, user_id, folder, sent_at DESC);
CREATE INDEX idx_mail_messages_link ON mail_messages(organization_id, link_type, link_id);
