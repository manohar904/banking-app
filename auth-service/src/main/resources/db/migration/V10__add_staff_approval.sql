-- Staff can add colleagues in the app. While there is only one member of staff, they add the second alone; after
-- that, a new member of staff waits (pending) until someone other than whoever added them approves, and can't sign
-- in until then.
ALTER TABLE users
    ADD COLUMN pending             BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN added_by_user_id    BIGINT,
    ADD COLUMN approved_by_user_id BIGINT,
    ADD CONSTRAINT users_pending_is_staff CHECK (NOT pending OR role = 'STAFF');
