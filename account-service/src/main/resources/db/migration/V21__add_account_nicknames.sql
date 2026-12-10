-- A name the customer gives an account, such as "Bills" or "Rainy day", shown instead of its type.
-- Empty means no nickname. Kept out of events, like other free text.
ALTER TABLE accounts ADD COLUMN nickname VARCHAR(30) CHECK (length(btrim(nickname)) > 0);
