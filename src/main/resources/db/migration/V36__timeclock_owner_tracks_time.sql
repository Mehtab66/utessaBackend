-- Practice owners usually don't clock in. Off by default: owners don't see "My time" pages and are left
-- out of schedules, timesheets, attendance and payroll. Practices whose owner already clocked in keep it on.

ALTER TABLE tc_settings ADD COLUMN owner_tracks_time BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE tc_settings s SET owner_tracks_time = TRUE
WHERE EXISTS (
    SELECT 1 FROM tc_entries e
    JOIN memberships m ON m.user_id = e.user_id AND m.organization_id = e.organization_id
    WHERE e.organization_id = s.organization_id AND m.role = 'OWNER'
);
