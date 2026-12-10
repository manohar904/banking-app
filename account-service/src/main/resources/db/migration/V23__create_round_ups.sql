-- Round-ups: each payment out of an account is rounded up to the next 1, 5 or 10, and the difference
-- moves to one of the customer's savings accounts. Both sides are ledger entries like a transfer's.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN'));

ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_transfer_details_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_transfer_details_check CHECK (
    (type IN ('TRANSFER_OUT', 'TRANSFER_IN', 'ROUND_UP_OUT', 'ROUND_UP_IN')) = (transfer_id IS NOT NULL)
    AND (transfer_id IS NULL) = (counterparty_account_number IS NULL));

-- One rule per account the payments leave. Removed with either account.
CREATE TABLE round_ups (
    account_id         BIGINT         PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    savings_account_id BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    round_to           NUMERIC(19, 2) NOT NULL CHECK (round_to IN (1, 5, 10)),
    created_at         TIMESTAMPTZ    NOT NULL,
    updated_at         TIMESTAMPTZ    NOT NULL,
    CHECK (account_id <> savings_account_id)
);

CREATE INDEX idx_round_ups_savings ON round_ups (savings_account_id);
