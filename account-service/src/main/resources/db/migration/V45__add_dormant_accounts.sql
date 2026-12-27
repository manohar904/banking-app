-- An account nobody has used for a long time is dormant: money can still come in, but none goes out until staff
-- reactivate it. Set when it is; empty for an account in use.
ALTER TABLE accounts ADD COLUMN dormant_since TIMESTAMPTZ;
-- Counts as use, so a reactivated account is not marked again the next night.
ALTER TABLE accounts ADD COLUMN reactivated_at TIMESTAMPTZ;
