-- What a customer says a payment out of their account was for, such as GROCERIES. One per ledger entry;
-- entries without one fall back to a category worked out from their type (see TransactionCategories).
-- The ledger itself is never changed. An account with history cannot be deleted, so no cascade.
CREATE TABLE transaction_categories (
    transaction_id BIGINT      PRIMARY KEY REFERENCES account_transactions (id),
    account_id     BIGINT      NOT NULL REFERENCES accounts (id),
    category       VARCHAR(20) NOT NULL CHECK (category IN ('GROCERIES', 'BILLS', 'TRANSPORT', 'EATING_OUT',
                       'SHOPPING', 'ENTERTAINMENT', 'HEALTH', 'HOME', 'TRAVEL', 'CASH', 'SAVINGS',
                       'LOANS_AND_CARDS', 'GIFTS', 'OTHER')),
    set_at         TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_transaction_categories_account ON transaction_categories (account_id);
