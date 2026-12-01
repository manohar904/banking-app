-- What the bell in the app shows a customer: the same things as transaction emails, kept for 90 days.
-- event_id stops a redelivered event from showing twice.
CREATE TABLE notifications (
    id          BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id    VARCHAR(64)  NOT NULL UNIQUE,
    customer_id BIGINT       NOT NULL REFERENCES customers (id) ON DELETE CASCADE,
    type        VARCHAR(64)  NOT NULL,
    title       TEXT         NOT NULL,
    detail      TEXT         NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    read_at     TIMESTAMPTZ
);

CREATE INDEX idx_notifications_customer ON notifications (customer_id, id DESC);
CREATE INDEX idx_notifications_unread ON notifications (customer_id) WHERE read_at IS NULL;
CREATE INDEX idx_notifications_created_at ON notifications (created_at);
