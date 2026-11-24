-- Pending slot: a Customer has at most one Pending Order per Event.
CREATE UNIQUE INDEX orders_one_pending ON orders (customer_id, event_id) WHERE status = 'PENDING';

-- Seat Cap: sums the Customer's Paid Orders for the Event.
CREATE INDEX orders_customer_event_status ON orders (customer_id, event_id, status);
