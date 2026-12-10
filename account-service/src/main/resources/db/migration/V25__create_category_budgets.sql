-- A monthly amount a customer means to spend at most on one category from one account, such as
-- GROCERIES 300.00. The customer is told once a month at 80% and once when it is passed; the
-- alerted_* columns hold the month (its first day) each was last sent for. Nothing is ever stopped.
CREATE TABLE category_budgets (
    account_id      BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    category        VARCHAR(20)    NOT NULL CHECK (category IN ('GROCERIES', 'BILLS', 'TRANSPORT', 'EATING_OUT',
                        'SHOPPING', 'ENTERTAINMENT', 'HEALTH', 'HOME', 'TRAVEL', 'CASH', 'SAVINGS',
                        'LOANS_AND_CARDS', 'GIFTS', 'OTHER')),
    amount          NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    alerted_80_for  DATE,
    alerted_100_for DATE,
    created_at      TIMESTAMPTZ    NOT NULL,
    updated_at      TIMESTAMPTZ    NOT NULL,
    PRIMARY KEY (account_id, category)
);
