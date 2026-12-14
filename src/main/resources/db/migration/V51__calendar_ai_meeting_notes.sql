-- Phase 7: AI meeting notes from Google Meet transcripts (after the meeting; no bot joins the call).
-- Nothing reaches a record or becomes a task until a person approves the notes.

ALTER TABLE cal_settings
    -- Owner/admin switch; can only be turned on with both BAAs confirmed (Google above, and the AI provider here)
    ADD COLUMN ai_notes_enabled       BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN ai_baa_confirmed_at    TIMESTAMPTZ,
    ADD COLUMN ai_baa_confirmed_by    UUID,
    -- Patient meetings are left out unless this is on (and the patient agreed on the meeting)
    ADD COLUMN ai_patient_meetings    BOOLEAN NOT NULL DEFAULT FALSE,
    -- How long the transcript text is kept after the notes are made; 0 = never kept (only the approved notes stay)
    ADD COLUMN transcript_keep_days   INT     NOT NULL DEFAULT 0;

ALTER TABLE cal_events
    -- The organizer asked for AI notes on this meeting
    ADD COLUMN ai_notes_wanted        BOOLEAN NOT NULL DEFAULT FALSE,
    -- Patient meetings: staff recorded that the patient agreed to the meeting being transcribed
    ADD COLUMN transcript_consent_at  TIMESTAMPTZ,
    ADD COLUMN transcript_consent_by  UUID;

CREATE INDEX idx_cal_events_ai_notes ON cal_events(ends_at) WHERE ai_notes_wanted = TRUE;

CREATE TABLE cal_meeting_notes (
    id                    UUID PRIMARY KEY,
    organization_id       UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    event_id              UUID NOT NULL UNIQUE REFERENCES cal_events(id) ON DELETE CASCADE,
    -- WAITING (for Google's transcript), NO_TRANSCRIPT, DRAFT (ready to review), APPROVED, DISCARDED, FAILED
    status                VARCHAR(20)  NOT NULL DEFAULT 'WAITING',
    conference_record     VARCHAR(255),
    transcript_name       VARCHAR(255),
    transcript_text       TEXT,
    transcript_expires_at TIMESTAMPTZ,
    summary               TEXT,
    -- JSON arrays: ["decision", ...] and [{"title":..,"owner":..,"dueDate":..}, ...]
    decisions             TEXT,
    action_items          TEXT,
    model                 VARCHAR(80),
    checks                INT          NOT NULL DEFAULT 0,
    next_check_at         TIMESTAMPTZ,
    last_error            VARCHAR(500),
    approved_by           UUID,
    approved_at           TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_cal_meeting_notes_status CHECK (status IN ('WAITING', 'NO_TRANSCRIPT', 'DRAFT', 'APPROVED', 'DISCARDED', 'FAILED'))
);
CREATE INDEX idx_cal_meeting_notes_due ON cal_meeting_notes(next_check_at) WHERE status = 'WAITING';
CREATE INDEX idx_cal_meeting_notes_transcript ON cal_meeting_notes(transcript_expires_at) WHERE transcript_text IS NOT NULL;
