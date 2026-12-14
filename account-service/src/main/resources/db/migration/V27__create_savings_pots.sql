-- Savings pots: named parts of a savings account's balance, such as "Holiday" or "Car repairs". Money in a
-- pot stays in the account and earns interest, but can't be withdrawn or sent until it is taken out of the
-- pot again. accounts.set_aside is the total in the account's pots, kept with the balance so that every
-- withdrawal checks it under the account's own lock.
ALTER TABLE accounts ADD COLUMN set_aside NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (set_aside >= 0);
ALTER TABLE accounts ADD CONSTRAINT accounts_set_aside_within_balance CHECK (set_aside <= GREATEST(balance, 0));

CREATE TABLE savings_pots (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- Only an account with nothing in its pots (a zero balance) can be deleted, so this only drops empty pots.
    account_id    BIGINT         NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    name          VARCHAR(30)    NOT NULL CHECK (length(btrim(name)) > 0),
    amount        NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (amount >= 0),
    -- What the customer would like to have in it. Optional.
    target_amount NUMERIC(19, 2) CHECK (target_amount > 0),
    created_at    TIMESTAMPTZ    NOT NULL,
    updated_at    TIMESTAMPTZ    NOT NULL
);

CREATE UNIQUE INDEX uq_savings_pots_name ON savings_pots (account_id, lower(name));
