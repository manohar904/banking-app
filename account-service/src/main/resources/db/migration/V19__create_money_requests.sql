-- One customer asking another for money. The person asked pays it as an ordinary transfer, which
-- counts towards their daily limit, or declines it. Unanswered requests expire after 30 days.
CREATE TABLE money_requests (
    id                    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Customers live in the customer service's database, so there are no foreign keys for them.
    requester_customer_id BIGINT         NOT NULL,
    -- The requester's account the money goes to.
    to_account_id         BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Who is asked: whoever owned the account number given, when the request was made.
    payer_customer_id     BIGINT         NOT NULL,
    payer_account_number  VARCHAR(12)    NOT NULL CHECK (payer_account_number ~ '^[0-9]{12}$'),
    amount                NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    -- What it is for, shown to both. Kept out of events, like other free text.
    note                  VARCHAR(100),
    status                VARCHAR(20)    NOT NULL DEFAULT 'REQUESTED'
                          CHECK (status IN ('REQUESTED', 'PAID', 'DECLINED', 'CANCELLED', 'EXPIRED')),
    created_at            TIMESTAMPTZ    NOT NULL DEFAULT now(),
    expires_at            TIMESTAMPTZ    NOT NULL,
    answered_at           TIMESTAMPTZ,
    paid_from_account_id  BIGINT REFERENCES accounts (id) ON DELETE SET NULL,
    CHECK (requester_customer_id <> payer_customer_id),
    CHECK ((status = 'REQUESTED') = (answered_at IS NULL))
);

CREATE INDEX idx_money_requests_requester ON money_requests (requester_customer_id, id);
CREATE INDEX idx_money_requests_payer ON money_requests (payer_customer_id, id);
CREATE INDEX idx_money_requests_open ON money_requests (expires_at) WHERE status = 'REQUESTED';
