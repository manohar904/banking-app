-- Cashback: a small share of each card purchase is paid back into one of the customer's accounts, on the
-- first of each month for the purchases of the months before.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST', 'CASHBACK'));

-- Where the customer asked for it to go. Without one it goes to their oldest checking account.
ALTER TABLE cards ADD COLUMN cashback_account_id BIGINT REFERENCES accounts (id) ON DELETE SET NULL;

-- One payment of cashback into an account.
CREATE TABLE card_cashback_payouts (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    card_id    BIGINT         NOT NULL REFERENCES cards (id),
    account_id BIGINT         NOT NULL REFERENCES accounts (id),
    amount     NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    paid_at    TIMESTAMPTZ    NOT NULL
);

CREATE INDEX idx_card_cashback_payouts_card ON card_cashback_payouts (card_id, id);

-- What each purchase earned. Waiting to be paid while payout_id is empty. Purchases made before this was
-- added earn nothing.
CREATE TABLE card_cashback (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    card_id             BIGINT         NOT NULL REFERENCES cards (id),
    card_transaction_id BIGINT         NOT NULL UNIQUE REFERENCES card_transactions (id),
    amount              NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    earned_at           TIMESTAMPTZ    NOT NULL,
    payout_id           BIGINT REFERENCES card_cashback_payouts (id)
);

CREATE INDEX idx_card_cashback_waiting ON card_cashback (card_id, earned_at) WHERE payout_id IS NULL;
