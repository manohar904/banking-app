-- Children's accounts. Staff mark a customer as a child of another customer, their parent or guardian. The parent
-- sees the child's accounts, can pay them weekly pocket money and can set a lower daily transfer limit for them.
-- Children can't have credit cards, loans or overdrafts. Customers live in the customer service's database, so
-- there is no foreign key to them.
CREATE TABLE children (
    child_customer_id            BIGINT PRIMARY KEY,
    parent_customer_id           BIGINT         NOT NULL,
    created_at                   TIMESTAMPTZ    NOT NULL,
    -- Weekly pocket money, from one of the parent's accounts into one of the child's. All null when not set up.
    pocket_money_amount          NUMERIC(19, 2) CHECK (pocket_money_amount > 0),
    pocket_money_from_account_id BIGINT REFERENCES accounts (id) ON DELETE SET NULL,
    pocket_money_to_account_id   BIGINT REFERENCES accounts (id) ON DELETE SET NULL,
    -- 1 is Monday, 7 Sunday.
    pocket_money_day             SMALLINT CHECK (pocket_money_day BETWEEN 1 AND 7),
    -- The next day it is due, in the transfer limit's time zone.
    pocket_money_next_on         DATE,
    -- Why the last payment could not be made, until one is.
    pocket_money_problem         TEXT,
    updated_at                   TIMESTAMPTZ    NOT NULL,
    CHECK (child_customer_id <> parent_customer_id),
    CHECK ((pocket_money_amount IS NULL) = (pocket_money_day IS NULL)),
    CHECK ((pocket_money_amount IS NULL) = (pocket_money_next_on IS NULL))
);

CREATE INDEX idx_children_parent ON children (parent_customer_id);
CREATE INDEX idx_children_pocket_money_due ON children (pocket_money_next_on) WHERE pocket_money_amount IS NOT NULL;

-- Set by the child's parent: lower than the staff or bank limit. The child can't remove or raise it.
ALTER TABLE customer_transfer_limits ADD COLUMN parent_limit NUMERIC(19, 2) CHECK (parent_limit >= 0);
