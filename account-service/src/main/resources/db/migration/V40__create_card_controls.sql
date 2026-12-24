-- Card spending controls. The customer (or staff) turns online, international and contactless use of a card on or
-- off, and can set the most it may spend in a calendar month. A card with no row here allows everything, as before.
-- A purchase a control stops is refused, and the customer is told why.
CREATE TABLE card_controls (
    card_id               BIGINT PRIMARY KEY REFERENCES cards (id) ON DELETE CASCADE,
    online_allowed        BOOLEAN        NOT NULL DEFAULT TRUE,
    international_allowed BOOLEAN        NOT NULL DEFAULT TRUE,
    contactless_allowed   BOOLEAN        NOT NULL DEFAULT TRUE,
    -- Null: no cap of its own (the credit limit still applies).
    monthly_cap           NUMERIC(19, 2) CHECK (monthly_cap > 0),
    updated_at            TIMESTAMPTZ    NOT NULL
);
