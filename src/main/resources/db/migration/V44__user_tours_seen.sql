-- Welcome tour: which tours each person has already seen ("welcome" after signup, or a module id).
CREATE TABLE user_tours_seen (
    user_id  UUID        NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    tour_id  VARCHAR(40) NOT NULL,
    seen_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, tour_id)
);
