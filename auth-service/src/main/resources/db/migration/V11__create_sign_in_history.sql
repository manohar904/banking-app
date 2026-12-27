-- Each person's recent sign-ins and failed tries, which they can look through for ones that weren't them. Only the
-- kind of browser and network, never the address, and nothing for emails that nobody signs in with.
CREATE TABLE sign_in_history (
    id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    outcome VARCHAR(20) NOT NULL CHECK (outcome IN ('SIGNED_IN', 'WRONG_PASSWORD', 'WRONG_CODE')),
    browser VARCHAR(60) NOT NULL,
    network VARCHAR(30) NOT NULL,
    at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_sign_in_history_user ON sign_in_history (user_id, id);
-- For forgetting old ones.
CREATE INDEX idx_sign_in_history_at ON sign_in_history (at);
