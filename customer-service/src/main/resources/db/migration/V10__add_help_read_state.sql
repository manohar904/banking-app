-- Messages with the bank: each side sees which conversations have something new, and staff can start one.
-- The bank's side is shared: once any member of staff has opened a conversation, it is read for all of them.
ALTER TABLE help_requests
    -- True when staff started it, rather than the customer asking.
    ADD COLUMN opened_by_bank           BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN customer_last_message_at TIMESTAMPTZ,
    ADD COLUMN bank_last_message_at     TIMESTAMPTZ,
    ADD COLUMN customer_read_at         TIMESTAMPTZ,
    ADD COLUMN bank_read_at             TIMESTAMPTZ;

-- Conversations from before count as read, except questions still waiting for the bank: staff should see those.
UPDATE help_requests r SET
    customer_last_message_at = (SELECT max(m.created_at) FROM help_messages m WHERE m.request_id = r.id AND NOT m.from_bank),
    bank_last_message_at     = (SELECT max(m.created_at) FROM help_messages m WHERE m.request_id = r.id AND m.from_bank),
    customer_read_at         = now(),
    bank_read_at             = CASE WHEN r.status = 'WAITING_FOR_BANK' THEN NULL ELSE now() END;
