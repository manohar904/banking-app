-- A card reported lost, stolen or damaged gets a new number and expiry date in place. What is owed, the
-- limit, statements and activity stay with it; the old number is never valid again. Each replacement is
-- kept here, so the card's page can say which numbers it used to have and why they were replaced.
CREATE TABLE card_replacements (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    card_id        BIGINT      NOT NULL REFERENCES cards (id),
    old_last_four  VARCHAR(4)  NOT NULL CHECK (old_last_four ~ '^[0-9]{4}$'),
    new_last_four  VARCHAR(4)  NOT NULL CHECK (new_last_four ~ '^[0-9]{4}$'),
    -- LOST, STOLEN or DAMAGED
    reason         VARCHAR(20) NOT NULL CHECK (reason IN ('LOST', 'STOLEN', 'DAMAGED')),
    replaced_at    TIMESTAMPTZ NOT NULL,
    CHECK (old_last_four <> new_last_four)
);

CREATE INDEX idx_card_replacements_card_id ON card_replacements (card_id, id);
