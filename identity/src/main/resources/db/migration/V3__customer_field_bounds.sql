-- Bound Customer email (RFC 5321) and full_name at the database layer as defense in depth (A3).
ALTER TABLE customers
    ADD CONSTRAINT chk_customers_email_length CHECK (char_length(email) <= 254),
    ADD CONSTRAINT chk_customers_full_name_length CHECK (char_length(full_name) <= 255);
