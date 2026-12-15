-- Disputes: a customer reports a card purchase or a transfer they sent that is wrong or was not them. Staff
-- look into it and refund it or turn it down. The bank pays refunds; nothing is taken back from the receiver.
ALTER TABLE account_transactions DROP CONSTRAINT account_transactions_type_check;
ALTER TABLE account_transactions ADD CONSTRAINT account_transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER_OUT', 'TRANSFER_IN', 'LOAN_PAYOUT', 'LOAN_REPAYMENT',
                    'CARD_PAYMENT', 'INTEREST', 'ROUND_UP_OUT', 'ROUND_UP_IN', 'OVERDRAFT_INTEREST', 'CASHBACK',
                    'FIXED_DEPOSIT_OUT', 'FIXED_DEPOSIT_IN', 'REFUND'));

-- On a card a refund lowers what is owed, like a payment, but comes from no account.
ALTER TABLE card_transactions DROP CONSTRAINT card_transactions_type_check;
ALTER TABLE card_transactions ADD CONSTRAINT card_transactions_type_check
    CHECK (type IN ('PURCHASE', 'PAYMENT', 'INTEREST', 'REFUND'));

CREATE TABLE disputes (
    id                     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Who reported it. Customers live in the customer service's database, so there is no foreign key.
    customer_id            BIGINT         NOT NULL,
    -- Exactly one of these: the purchase, or the transfer's entry on the account it left. Each can be
    -- disputed once, so it can't be refunded twice.
    card_transaction_id    BIGINT UNIQUE REFERENCES card_transactions (id),
    account_transaction_id BIGINT UNIQUE REFERENCES account_transactions (id),
    amount                 NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    reason                 VARCHAR(20)    NOT NULL
        CHECK (reason IN ('NOT_ME', 'WRONG_AMOUNT', 'NOT_RECEIVED', 'PAID_TWICE', 'OTHER')),
    -- The customer's words, and the bank's answer to them. Both stay out of events, like other free text.
    details                VARCHAR(500),
    answer                 VARCHAR(500),
    status                 VARCHAR(20)    NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'REFUNDED', 'REJECTED')),
    created_at             TIMESTAMPTZ    NOT NULL,
    resolved_at            TIMESTAMPTZ,
    resolved_by_user_id    BIGINT,
    CHECK ((card_transaction_id IS NULL) <> (account_transaction_id IS NULL)),
    CHECK ((status = 'OPEN') = (resolved_at IS NULL)),
    CHECK (status <> 'REJECTED' OR answer IS NOT NULL)
);

CREATE INDEX idx_disputes_open ON disputes (id) WHERE status = 'OPEN';
CREATE INDEX idx_disputes_customer ON disputes (customer_id, id);
