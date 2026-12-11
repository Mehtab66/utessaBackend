-- Phase 3: create and manage meetings (with Google Meet) from Utessa.
-- Writes to Google are tried at once; when Google can't be reached the change waits on the event row
-- (write_status PENDING) and a job retries it. Each Utessa meeting has a fixed Google event id
-- (its UUID without dashes) and each Meet request a fixed request id, so retries never make duplicates.

ALTER TABLE cal_events
    -- NONE (in step with Google), PENDING (waiting to be sent), FAILED (gave up; shown with Retry)
    ADD COLUMN write_status      VARCHAR(20)  NOT NULL DEFAULT 'NONE',
    -- CREATE, UPDATE or DELETE
    ADD COLUMN write_action      VARCHAR(20),
    -- ONE (this event) or ALL (the whole repeating series), for deletes
    ADD COLUMN write_scope       VARCHAR(10),
    ADD COLUMN write_attempts    INT          NOT NULL DEFAULT 0,
    ADD COLUMN next_write_at     TIMESTAMPTZ,
    ADD COLUMN write_error       VARCHAR(500),
    ADD COLUMN notify_attendees  BOOLEAN      NOT NULL DEFAULT TRUE,
    -- Google Meet: wanted on this meeting, and where the link stands (NONE, PENDING, READY, FAILED)
    ADD COLUMN meet_wanted       BOOLEAN      NOT NULL DEFAULT FALSE,
    ADD COLUMN meet_status       VARCHAR(20)  NOT NULL DEFAULT 'NONE',
    -- bumped for each new Meet request, so a retry of the same request never makes a second room
    ADD COLUMN meet_version      INT          NOT NULL DEFAULT 0,
    -- RRULE of a repeating meeting created in Utessa (kept until Google's copies arrive)
    ADD COLUMN recurrence        VARCHAR(500),
    -- popup reminder in minutes; NULL = the calendar's default reminders
    ADD COLUMN reminder_minutes  INT,
    -- Google's "guests can modify" flag: guests may then change the meeting too
    ADD COLUMN guests_can_modify BOOLEAN      NOT NULL DEFAULT FALSE,
    ADD COLUMN created_by_user_id UUID;

-- The retry job looks for due writes and Meet links still being made.
CREATE INDEX idx_cal_events_pending_write ON cal_events (next_write_at) WHERE write_status = 'PENDING';
CREATE INDEX idx_cal_events_meet_pending ON cal_events (updated_at) WHERE meet_status = 'PENDING';
