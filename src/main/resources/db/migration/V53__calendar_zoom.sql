-- Zoom meeting links (roadmap phase 8, part 2). Zoom is not a calendar: each person connects their own Zoom
-- account (a cal_connections row with provider ZOOM and no calendars), and a meeting saved to Google or Outlook can
-- carry a Zoom link instead of Google Meet or Teams.

ALTER TABLE cal_settings ADD COLUMN zoom_enabled BOOLEAN NOT NULL DEFAULT TRUE;

-- zoom_url: the Zoom join link found on the event (set by Utessa, or read from the invite text on sync).
-- zoom_meeting_id: only when Utessa made the Zoom meeting from this event, so Utessa may change or delete it.
ALTER TABLE cal_events ADD COLUMN zoom_url VARCHAR(500);
ALTER TABLE cal_events ADD COLUMN zoom_meeting_id VARCHAR(40);
