-- The W3C traceparent of the request that recorded the event, so the trace can follow it to Kafka.
-- Empty for events from background jobs, which are not traced.
ALTER TABLE outbox_events ADD COLUMN traceparent VARCHAR(55);
