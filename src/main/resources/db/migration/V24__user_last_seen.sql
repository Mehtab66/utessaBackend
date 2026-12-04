-- When a person last used the app (any signed-in request). Written at most every few minutes per person.
ALTER TABLE users ADD COLUMN last_seen_at TIMESTAMPTZ;
