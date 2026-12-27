-- Recurring deposits: the same amount saved from an account every month for a set number of months, at a fixed
-- rate. Everything saved comes back to the same account with its interest at the end, or earlier with less.
-- The new types are longer than the 20 characters there was room for.
ALTER TABLE account_transactions ALTER COLUMN type TYPE VARCHAR(30);
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST', 'CASHBACK',
                    'FIXED_DEPOSIT_OUT', 'FIXED_DEPOSIT_IN', 'REFUND', 'RECURRING_DEPOSIT_OUT',
                    'RECURRING_DEPOSIT_IN'));

CREATE TABLE recurring_deposits (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Where the money comes from each month and goes back to.
    account_id        BIGINT         NOT NULL REFERENCES accounts (id),
    monthly_amount    NUMERIC(19, 2) NOT NULL CHECK (monthly_amount > 0),
    term_months       INTEGER        NOT NULL CHECK (term_months > 0),
    -- Percent a year, both fixed when the deposit is opened. early_annual_rate applies when it is closed early.
    annual_rate       NUMERIC(5, 2)  NOT NULL CHECK (annual_rate >= 0),
    early_annual_rate NUMERIC(5, 2)  NOT NULL CHECK (early_annual_rate >= 0 AND early_annual_rate <= annual_rate),
    opened_on         DATE           NOT NULL,
    matures_on        DATE           NOT NULL CHECK (matures_on > opened_on),
    -- How many of the monthly payments are behind us, taken or missed. The next is due that many months after
    -- opened_on.
    months_done       INTEGER        NOT NULL DEFAULT 0 CHECK (months_done BETWEEN 0 AND term_months),
    -- The customer has been told that the next payment could not be taken yet.
    problem_told      BOOLEAN        NOT NULL DEFAULT FALSE,
    status            VARCHAR(20)    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'MATURED', 'CLOSED_EARLY')),
    -- Set when it is paid out.
    interest_paid     NUMERIC(19, 2) CHECK (interest_paid >= 0),
    closed_on         DATE,
    created_at        TIMESTAMPTZ    NOT NULL,
    CHECK ((status = 'ACTIVE') = (closed_on IS NULL)),
    CHECK ((status = 'ACTIVE') = (interest_paid IS NULL))
);

CREATE INDEX idx_recurring_deposits_account ON recurring_deposits (account_id, id);
CREATE INDEX idx_recurring_deposits_active ON recurring_deposits (id) WHERE status = 'ACTIVE';

-- The monthly payments that were taken. A missed month has no row.
CREATE TABLE recurring_deposit_payments (
    deposit_id BIGINT         NOT NULL REFERENCES recurring_deposits (id),
    -- 1 for the one taken when it was opened. The key means no month can be taken twice.
    number     INTEGER        NOT NULL CHECK (number > 0),
    amount     NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    paid_on    DATE           NOT NULL,
    PRIMARY KEY (deposit_id, number)
);
