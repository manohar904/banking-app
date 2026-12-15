-- Codes that confirm a large transfer a customer sends (see TransferConfirmations). The code itself is never
-- stored, only a hash of it with the row's id. A code works once, for one transfer of one amount to one account,
-- for a few minutes and a few tries.
CREATE TABLE transfer_confirmations (
    id                UUID           PRIMARY KEY,
    -- Customers live in the customer service's database, so there is no foreign key.
    customer_id       BIGINT         NOT NULL,
    from_account_id   BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    to_account_number VARCHAR(12)    NOT NULL,
    amount            NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    code_hash         VARCHAR(64)    NOT NULL,
    attempts          INTEGER        NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ    NOT NULL,
    expires_at        TIMESTAMPTZ    NOT NULL,
    used_at           TIMESTAMPTZ
);

CREATE INDEX idx_transfer_confirmations_customer ON transfer_confirmations (customer_id, created_at);
