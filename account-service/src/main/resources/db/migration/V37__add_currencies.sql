-- Foreign currency accounts. The bank's own currency is INR: every amount from before this is in rupees. Staff can
-- open an account in USD, EUR, GBP or AED, at the rates they set. Money moved between accounts in different
-- currencies is converted, at the staff's rate less a small margin, and the customer sees what they get first.
ALTER TABLE accounts
    ADD COLUMN currency VARCHAR(3) NOT NULL DEFAULT 'INR' CHECK (currency IN ('INR', 'USD', 'EUR', 'GBP', 'AED'));

-- How many rupees one unit of each foreign currency is worth, set by staff. Never removed once set, so an account
-- in that currency always has a rate.
CREATE TABLE exchange_rates (
    currency     VARCHAR(3)        PRIMARY KEY CHECK (currency IN ('USD', 'EUR', 'GBP', 'AED')),
    inr_per_unit NUMERIC(19, 6) NOT NULL CHECK (inr_per_unit > 0),
    updated_at   TIMESTAMPTZ    NOT NULL
);

-- Each entry's value in rupees when it was made, so limits, reports and the staff dashboard can add up entries from
-- accounts in different currencies. Filled in by the trigger below, so no code that writes entries has to.
ALTER TABLE account_transactions ADD COLUMN amount_inr NUMERIC(19, 2);
UPDATE account_transactions SET amount_inr = amount;
ALTER TABLE account_transactions ALTER COLUMN amount_inr SET NOT NULL;

CREATE FUNCTION fill_amount_inr() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.amount_inr IS NULL THEN
        SELECT round(NEW.amount * coalesce(r.inr_per_unit, 1), 2) INTO NEW.amount_inr
        FROM accounts a LEFT JOIN exchange_rates r ON r.currency = a.currency
        WHERE a.id = NEW.account_id;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER account_transactions_amount_inr BEFORE INSERT ON account_transactions
    FOR EACH ROW EXECUTE FUNCTION fill_amount_inr();

-- The money side of a transfer between currencies, on the entry of the account it arrived in: what was sent, in which
-- currency, and the rate the customer got (units of this account's currency per unit sent, margin included).
ALTER TABLE account_transactions
    ADD COLUMN original_amount   NUMERIC(19, 2) CHECK (original_amount > 0),
    ADD COLUMN original_currency VARCHAR(3),
    ADD COLUMN exchange_rate     NUMERIC(19, 8) CHECK (exchange_rate > 0),
    ADD CONSTRAINT account_transactions_conversion_check
        CHECK ((original_amount IS NULL) = (original_currency IS NULL)
           AND (original_amount IS NULL) = (exchange_rate IS NULL));
