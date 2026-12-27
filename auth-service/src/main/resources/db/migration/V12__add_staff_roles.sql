-- What each member of staff may do. Everyone already on the staff keeps full access. Staff without a role (added by
-- an older version of the service during an update) can only read.
ALTER TABLE users ADD COLUMN staff_role VARCHAR(20) CHECK (staff_role IN ('MANAGER', 'TELLER', 'AUDITOR'));
UPDATE users SET staff_role = 'MANAGER' WHERE role = 'STAFF';
ALTER TABLE users ADD CONSTRAINT users_staff_role_is_staff CHECK (staff_role IS NULL OR role = 'STAFF');
