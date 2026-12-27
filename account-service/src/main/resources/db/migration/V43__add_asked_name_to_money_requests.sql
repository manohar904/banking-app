-- The payment name (such as ramu@bank) a request was sent to, when it wasn't an account number. Only for showing
-- the asker who they asked: the account it stood for then is in payer_account_number.
ALTER TABLE money_requests ADD COLUMN payer_address VARCHAR(30);
