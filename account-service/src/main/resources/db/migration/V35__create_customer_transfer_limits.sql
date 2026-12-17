-- Each customer's own daily transfer limit, where it differs from the bank's (CUSTOMER_DAILY_TRANSFER_LIMIT).
-- Staff set a lasting limit, or a higher one for one day only; a customer may lower their own. A customer
-- with no row here has the bank's limit. Customers live in the customer service's database, so there is no
-- foreign key.
CREATE TABLE customer_transfer_limits (
    customer_id BIGINT PRIMARY KEY,
    -- Set by staff, in place of the bank's limit. Null: the bank's.
    staff_limit NUMERIC(19, 2) CHECK (staff_limit >= 0),
    -- Set by staff for one day only (today_on, in the transfer limit's time zone). It replaces everything
    -- else that day, including the customer's own lower limit, since the customer asked for it.
    today_limit NUMERIC(19, 2) CHECK (today_limit >= 0),
    today_on    DATE,
    -- Set by the customer: lower than the staff or bank limit, never higher. Null: none.
    own_limit   NUMERIC(19, 2) CHECK (own_limit >= 0),
    updated_at  TIMESTAMPTZ    NOT NULL,
    CHECK ((today_limit IS NULL) = (today_on IS NULL))
);
