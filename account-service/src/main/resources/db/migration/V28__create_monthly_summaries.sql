-- Which customers have had which month's summary (see MonthlySummaries), so each hears once per month.
-- month is the month's first day. Customers live in the customer service's database: no foreign key.
CREATE TABLE monthly_summaries (
    customer_id BIGINT      NOT NULL,
    month       DATE        NOT NULL CHECK (EXTRACT(DAY FROM month) = 1),
    sent_at     TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (customer_id, month)
);
