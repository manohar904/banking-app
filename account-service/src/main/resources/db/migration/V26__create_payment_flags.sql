-- Transfers a customer sent that look unusual (see PaymentFlags), for staff to look at. The customer is
-- told when one is flagged. Payments are never stopped. reasons lists what matched, comma-separated:
-- LARGE_AMOUNT, NEW_PAYEE, RAPID.
CREATE TABLE payment_flags (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id      BIGINT         NOT NULL UNIQUE REFERENCES account_transactions (id),
    account_id          BIGINT         NOT NULL REFERENCES accounts (id),
    -- Customers live in the customer service's database, so there is no foreign key.
    customer_id         BIGINT         NOT NULL,
    to_account_number   VARCHAR(12)    NOT NULL,
    amount              NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    reasons             VARCHAR(100)   NOT NULL,
    status              VARCHAR(20)    NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'LOOKS_FINE', 'FRAUD')),
    created_at          TIMESTAMPTZ    NOT NULL,
    reviewed_at         TIMESTAMPTZ,
    reviewed_by_user_id BIGINT,
    -- What staff found, for the record. Kept out of events, like other free text.
    review_note         VARCHAR(500),
    CHECK ((status = 'OPEN') = (reviewed_at IS NULL))
);

CREATE INDEX idx_payment_flags_open ON payment_flags (created_at) WHERE status = 'OPEN';
CREATE INDEX idx_payment_flags_customer ON payment_flags (customer_id, created_at);
