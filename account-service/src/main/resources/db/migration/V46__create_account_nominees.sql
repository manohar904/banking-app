-- Who should receive the money in an account if its owner dies, and how much of it each.
CREATE TABLE account_nominees (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id    BIGINT       NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    name          VARCHAR(100) NOT NULL,
    relationship  VARCHAR(20)  NOT NULL CHECK (relationship IN ('SPOUSE', 'CHILD', 'PARENT', 'SIBLING', 'FRIEND', 'OTHER')),
    -- Of the money in the account. An account's nominees add up to 100, which the service checks.
    share_percent INTEGER      NOT NULL CHECK (share_percent BETWEEN 1 AND 100),
    set_at        TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_account_nominees_account ON account_nominees (account_id, id);
