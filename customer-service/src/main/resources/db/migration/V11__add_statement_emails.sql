-- Customers who ask for it get each month's statements by email. The first month to send; empty when it is off.
ALTER TABLE customers ADD COLUMN statement_emails_from DATE;

-- Which months each customer has been sent, so that each goes out once.
CREATE TABLE statement_emails (
    customer_id BIGINT      NOT NULL REFERENCES customers (id) ON DELETE CASCADE,
    -- The first day of the month the statements are for.
    month       DATE        NOT NULL,
    attempts    INTEGER     NOT NULL DEFAULT 0,
    sent_at     TIMESTAMPTZ,
    PRIMARY KEY (customer_id, month)
);
