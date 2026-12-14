-- Joint accounts: other customers who hold an account with its owner (accounts.customer_id). Each holder can
-- see it and send money from it, as the owner can. Staff add and remove holders.
CREATE TABLE account_holders (
    account_id  BIGINT      NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Customers live in the customer service's database, so there is no foreign key.
    customer_id BIGINT      NOT NULL,
    added_at    TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (account_id, customer_id)
);

CREATE INDEX idx_account_holders_customer ON account_holders (customer_id);

-- Who sent a transfer the customer sent themselves: on a joint account it may not be the owner, and each
-- holder's daily limit counts only what they sent. Empty for older entries, which were all the owner's.
ALTER TABLE account_transactions ADD COLUMN sent_by_customer_id BIGINT;
