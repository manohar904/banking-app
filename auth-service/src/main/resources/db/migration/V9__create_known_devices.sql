-- The browsers each person has signed in from, so a sign-in from a new one can be told to them.
-- The gateway gives each browser a random id in a cookie; only its SHA-256 hash is kept here.
CREATE TABLE known_devices (
    user_id       BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    device_hash   CHAR(64)    NOT NULL,
    first_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, device_hash)
);

-- For forgetting browsers that have not been used for a long time.
CREATE INDEX idx_known_devices_last_seen_at ON known_devices (last_seen_at);
