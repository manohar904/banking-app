-- Second approval. Some staff actions are only asked for: a big deposit, withdrawal or transfer, any overdraft
-- increase, a raised daily transfer limit and a large credit card limit. They are carried out when a second member
-- of staff, not the one who asked, approves; until then nothing has changed. A request not approved in time lapses.
CREATE TABLE approvals (
    id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind                 VARCHAR(30) NOT NULL CHECK (kind IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'OVERDRAFT',
                             'TRANSFER_LIMIT', 'TRANSFER_LIMIT_RESET', 'CARD_ISSUE', 'CARD_LIMIT')),
    -- Whose money or limit it is, for the staff's list.
    customer_id          BIGINT,
    -- What to carry out, as JSON with amounts as strings, and how it reads in the list.
    payload              TEXT        NOT NULL,
    summary              TEXT        NOT NULL,
    status               VARCHAR(20) NOT NULL DEFAULT 'PENDING'
                             CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    requested_by_user_id BIGINT      NOT NULL,
    requested_at         TIMESTAMPTZ NOT NULL,
    expires_at           TIMESTAMPTZ NOT NULL,
    decided_by_user_id   BIGINT,
    decided_at           TIMESTAMPTZ,
    note                 TEXT,
    CHECK ((status = 'PENDING') = (decided_at IS NULL)),
    CHECK (decided_by_user_id IS NULL OR status = 'CANCELLED' OR decided_by_user_id <> requested_by_user_id)
);

CREATE INDEX idx_approvals_pending ON approvals (requested_at) WHERE status = 'PENDING';
CREATE INDEX idx_approvals_decided ON approvals (decided_at DESC) WHERE status <> 'PENDING';
