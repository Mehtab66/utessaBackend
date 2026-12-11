-- Phase 4: Google push notifications (events.watch channels) and sync reliability.

-- One push channel per shown calendar. Only a SHA-256 hash of the channel's secret token is stored.
ALTER TABLE cal_calendars
    ADD COLUMN push_channel_id      VARCHAR(64),
    ADD COLUMN push_resource_id     VARCHAR(255),
    ADD COLUMN push_token_hash      VARCHAR(64),
    ADD COLUMN push_expires_at      TIMESTAMPTZ,
    -- When the next try to open a channel may happen (after a failure)
    ADD COLUMN push_retry_at        TIMESTAMPTZ,
    ADD COLUMN push_error           VARCHAR(500),
    -- Set by a Google notice; the push job syncs the calendar and clears it
    ADD COLUMN sync_requested_at    TIMESTAMPTZ;

CREATE UNIQUE INDEX uq_cal_calendars_push_channel ON cal_calendars(push_channel_id) WHERE push_channel_id IS NOT NULL;
CREATE INDEX idx_cal_calendars_sync_requested ON cal_calendars(sync_requested_at) WHERE sync_requested_at IS NOT NULL;

-- Notices received from Google. Used to handle each notice once (channel id + message number) and for history.
-- Google sends no body; nothing here comes from the request except these headers.
CREATE TABLE cal_push_notifications (
    id               UUID PRIMARY KEY,
    organization_id  UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    calendar_id      UUID REFERENCES cal_calendars(id) ON DELETE CASCADE,
    channel_id       VARCHAR(64)  NOT NULL,
    message_number   BIGINT       NOT NULL,
    -- sync, exists or not_exists
    resource_state   VARCHAR(20)  NOT NULL,
    received_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_cal_push_notice UNIQUE (channel_id, message_number)
);
CREATE INDEX idx_cal_push_notifications_received ON cal_push_notifications(received_at);
