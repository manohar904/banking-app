-- Notes staff keep about a customer, such as "Called on 3 Dec about a lost card". Customers never see them.
-- Removed with the customer.
CREATE TABLE customer_notes (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id    BIGINT        NOT NULL REFERENCES customers (id) ON DELETE CASCADE,
    -- The member of staff who wrote it. Users live in the auth service's database, so there is no foreign key.
    author_user_id BIGINT        NOT NULL,
    text           VARCHAR(1000) NOT NULL CHECK (length(btrim(text)) > 0),
    pinned         BOOLEAN       NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ   NOT NULL
);

CREATE INDEX idx_customer_notes_customer ON customer_notes (customer_id, created_at DESC);
