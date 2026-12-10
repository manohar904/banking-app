-- Splitting a bill sends one money request to each person sharing it. They share a split_id, so the
-- asker can see them together. Empty for requests made on their own.
ALTER TABLE money_requests ADD COLUMN split_id UUID;

CREATE INDEX idx_money_requests_split ON money_requests (split_id) WHERE split_id IS NOT NULL;
