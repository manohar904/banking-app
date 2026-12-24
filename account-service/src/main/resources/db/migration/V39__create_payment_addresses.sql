-- Pay by name. A customer picks a short name, shown as name@bank, that others can pay instead of typing a 12-digit
-- account number. Each customer has at most one; it pays into the account they choose, and goes when that account
-- is closed. Names are lowercase, so Ramu and ramu are the same name.
CREATE TABLE payment_addresses (
    handle      VARCHAR(20) PRIMARY KEY CHECK (handle ~ '^[a-z][a-z0-9.]{2,19}$' AND handle NOT LIKE '%..%'
                                              AND handle NOT LIKE '%.'),
    customer_id BIGINT      NOT NULL UNIQUE,
    account_id  BIGINT      NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at  TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL
);
