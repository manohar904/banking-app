-- Fixed deposits: money locked away from an account for a set number of months at a fixed rate. It comes back
-- to the same account with its interest when it matures, or earlier with less interest.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST', 'CASHBACK',
                    'FIXED_DEPOSIT_OUT', 'FIXED_DEPOSIT_IN'));

CREATE TABLE fixed_deposits (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Where the money came from and goes back to.
    account_id        BIGINT         NOT NULL REFERENCES accounts (id),
    principal         NUMERIC(19, 2) NOT NULL CHECK (principal > 0),
    term_months       INTEGER        NOT NULL CHECK (term_months > 0),
    -- Percent a year, both fixed when the deposit is opened. early_annual_rate applies when it is closed early.
    annual_rate       NUMERIC(5, 2)  NOT NULL CHECK (annual_rate >= 0),
    early_annual_rate NUMERIC(5, 2)  NOT NULL CHECK (early_annual_rate >= 0 AND early_annual_rate <= annual_rate),
    opened_on         DATE           NOT NULL,
    matures_on        DATE           NOT NULL CHECK (matures_on > opened_on),
    status            VARCHAR(20)    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'MATURED', 'CLOSED_EARLY')),
    -- Set when it is paid out.
    interest_paid     NUMERIC(19, 2) CHECK (interest_paid >= 0),
    closed_on         DATE,
    created_at        TIMESTAMPTZ    NOT NULL,
    CHECK ((status = 'ACTIVE') = (closed_on IS NULL)),
    CHECK ((status = 'ACTIVE') = (interest_paid IS NULL))
);

CREATE INDEX idx_fixed_deposits_account ON fixed_deposits (account_id, id);
CREATE INDEX idx_fixed_deposits_due ON fixed_deposits (matures_on) WHERE status = 'ACTIVE';
