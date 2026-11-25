-- A v1 OrderStateChanged Pending record has no claimedUntil. Store its null deadline and keep showing
-- the Seat Held until a newer change replaces it; a v2 Pending record still carries its exact deadline.
ALTER TABLE order_projection DROP CONSTRAINT order_projection_check;
ALTER TABLE order_projection ADD CONSTRAINT order_projection_claim_check
    CHECK (status = 'PENDING' OR claimed_until IS NULL);

ALTER TABLE seat_projection DROP CONSTRAINT seat_projection_check1;
ALTER TABLE seat_projection ADD CONSTRAINT seat_projection_claim_check
    CHECK (state = 'PENDING' OR claimed_until IS NULL);
