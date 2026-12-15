-- Overdrafts: staff can let a checking account's balance go below zero, down to its overdraft limit. Interest
-- is charged monthly on each day's overdrawn closing balance, as a ledger entry of its own.
ALTER TABLE accounts ADD COLUMN overdraft_limit NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (overdraft_limit >= 0);
ALTER TABLE accounts ADD CONSTRAINT accounts_overdraft_checking_only CHECK (overdraft_limit = 0 OR type = 'CHECKING');

-- Balances may now be negative, but only on an account with an overdraft. The application keeps them within
-- the limit; only overdraft interest may take an account past it, as a bank fee would.
ALTER TABLE accounts DROP CONSTRAINT accounts_balance_check;
ALTER TABLE accounts ADD CONSTRAINT accounts_balance_check CHECK (balance >= 0 OR overdraft_limit > 0);
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_balance_after_check;

ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST'));

-- Which months' overdraft interest each account has been charged (month is its first day), so a month is
-- charged once even with two copies of the service. amount is 0 when nothing was owed.
CREATE TABLE overdraft_interest_months (
    account_id BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    month      DATE           NOT NULL CHECK (EXTRACT(DAY FROM month) = 1),
    amount     NUMERIC(19, 2) NOT NULL CHECK (amount >= 0),
    charged_at TIMESTAMPTZ    NOT NULL,
    PRIMARY KEY (account_id, month)
);
