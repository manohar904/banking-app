-- Bill payments: staff keep a list of companies ("billers") that customers can pay from an account. Billers are
-- outside the bank, so the money leaves it; nothing is really sent anywhere, as with cash withdrawals.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST', 'CASHBACK',
                    'FIXED_DEPOSIT_OUT', 'FIXED_DEPOSIT_IN', 'REFUND', 'RECURRING_DEPOSIT_OUT',
                    'RECURRING_DEPOSIT_IN', 'SWEEP_OUT', 'SWEEP_IN', 'BILL_PAYMENT'));

-- Who was paid, as it was called then, so old statements don't change when a biller is renamed.
ALTER TABLE account_transactions ADD COLUMN biller_name VARCHAR(60);
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_biller_check
    CHECK ((type = 'BILL_PAYMENT') = (biller_name IS NOT NULL));

-- What customers sent today, for their daily limit, now includes bills.
DROP INDEX idx_account_transactions_customer_transfers;
CREATE INDEX idx_account_transactions_sent_by_customers ON account_transactions (account_id, created_at)
    WHERE by_customer;

CREATE TABLE billers (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name            VARCHAR(60) NOT NULL,
    category        VARCHAR(20) NOT NULL
        CHECK (category IN ('ELECTRICITY', 'GAS', 'WATER', 'PHONE', 'INTERNET', 'INSURANCE', 'SCHOOL', 'OTHER')),
    -- What the biller calls the number on its bills, such as "Consumer number".
    reference_label VARCHAR(40) NOT NULL,
    -- Customers can only pay active ones. A biller is never deleted: past payments keep it.
    active          BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX uq_billers_name ON billers (lower(name));

CREATE TABLE bill_payments (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Who paid: on a joint account, not always its owner.
    customer_id    BIGINT         NOT NULL,
    account_id     BIGINT         NOT NULL REFERENCES accounts (id),
    biller_id      BIGINT         NOT NULL REFERENCES billers (id),
    transaction_id BIGINT         NOT NULL UNIQUE REFERENCES account_transactions (id),
    -- The customer's number at the biller. Stays out of events, like other personal text.
    reference      VARCHAR(30)    NOT NULL,
    amount         NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    paid_at        TIMESTAMPTZ    NOT NULL
);

CREATE INDEX idx_bill_payments_customer ON bill_payments (customer_id, id);
CREATE INDEX idx_bill_payments_account ON bill_payments (account_id);
CREATE INDEX idx_bill_payments_biller ON bill_payments (biller_id);
