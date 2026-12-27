-- Auto-sweep: once a day, what a checking account holds above an amount the customer keeps in it moves to one of
-- their savings accounts.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST', 'CASHBACK',
                    'FIXED_DEPOSIT_OUT', 'FIXED_DEPOSIT_IN', 'REFUND', 'RECURRING_DEPOSIT_OUT',
                    'RECURRING_DEPOSIT_IN', 'SWEEP_OUT', 'SWEEP_IN'));

CREATE TABLE auto_sweeps (
    -- The checking account. Closing either account ends its sweep.
    account_id         BIGINT PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    savings_account_id BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- What stays in the checking account.
    keep_amount        NUMERIC(19, 2) NOT NULL CHECK (keep_amount >= 0),
    -- The next day it is looked at, whether or not anything moves then.
    next_on            DATE           NOT NULL,
    created_at         TIMESTAMPTZ    NOT NULL,
    updated_at         TIMESTAMPTZ    NOT NULL,
    CHECK (account_id <> savings_account_id)
);

CREATE INDEX idx_auto_sweeps_savings ON auto_sweeps (savings_account_id);
CREATE INDEX idx_auto_sweeps_due ON auto_sweeps (next_on);

-- Both sides of a sweep say which transfer they belong to and the other account.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_transfer_details_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_transfer_details_check CHECK (
    (type IN ('TRANSFER_OUT', 'TRANSFER_IN', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'SWEEP_OUT', 'SWEEP_IN'))
        = (transfer_id IS NOT NULL)
    AND (transfer_id IS NULL) = (counterparty_account_number IS NULL));
