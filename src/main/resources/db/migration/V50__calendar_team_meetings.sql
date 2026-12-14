-- Phase 6: internal team meetings. A meeting made in Utessa can have a kind and belong to a project.
-- Kinds live on the organizer's copy (the row made in Utessa); attendees find it by their email.

ALTER TABLE cal_events
    -- TEAM, ONE_TO_ONE, MANAGEMENT, PROVIDER or PROJECT; NULL = a general meeting
    ADD COLUMN meeting_kind VARCHAR(20),
    ADD COLUMN project_id   UUID REFERENCES pm_projects(id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_cal_events_meeting_kind
        CHECK (meeting_kind IS NULL OR meeting_kind IN ('TEAM', 'ONE_TO_ONE', 'MANAGEMENT', 'PROVIDER', 'PROJECT'));

CREATE INDEX idx_cal_events_kind ON cal_events(organization_id, starts_at) WHERE meeting_kind IS NOT NULL;
CREATE INDEX idx_cal_events_project ON cal_events(project_id) WHERE project_id IS NOT NULL;
-- Reminders look attendees up by email.
CREATE INDEX idx_cal_event_attendees_email ON cal_event_attendees(lower(email));
