-- Phase 8: other calendar providers. Microsoft 365 / Outlook calendars with Microsoft Teams links use the same
-- tables (cal_connections.provider = 'MICROSOFT'). Practices can turn Microsoft connections off.

ALTER TABLE cal_settings
    ADD COLUMN microsoft_enabled BOOLEAN NOT NULL DEFAULT TRUE;
