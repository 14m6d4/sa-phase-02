# Event Ticketing

English | [Tiếng Việt](GLOSSARY.vi.md)

Backend for selling seats to events: admins publish events, customers buy seats, with a hot on-sale (many customers contending for the same seats at once) as the central case.

## Language

### Catalogue

**Event**:
One occurrence of a show at a venue, at a specific start time, with its own Seats.
_Avoid_: Show, concert, performance

**Seat**:
A fixed, individually sellable position of an Event.
_Avoid_: Place, spot

**Upcoming**:
An Event that is published but not yet On Sale.

**On Sale**:
The state in which an Event's Seats can be ordered and paid. An Admin opens it; selling stops by itself once the Event has started.

**Cancelled Event**:
An Event an Admin called off. Final: its Pending Orders become Cancelled; Paid Orders and their Tickets stay valid, since refunds are not part of the model (#23).

### Buying

**Order**:
A Customer's claim on one or more Seats of a single Event, created in one step for all of its Seats or none of them. Starts Pending; becomes Paid once paid.
_Avoid_: Booking, reservation, cart

**Hold**:
The time-limited claim a Pending Order has on its Seats; when it lapses the Seats are free again. Not something a Customer creates on its own: it exists only as part of an Order.
_Avoid_: Lock, reservation

**Pending**:
An Order whose Hold is running and which has not been paid yet. A Customer has at most one Pending Order per Event.

**Expired**:
A Pending Order whose Hold has lapsed. Payment can no longer start, and once a short grace period for a payment already under way has passed, it no longer claims its Seats.

**Cancelled**:
A Pending Order that ended without payment because the Customer gave it up or its Event was cancelled; its Seats are free again. A Customer can never cancel a Paid Order.

**Paid**:
An Order whose payment succeeded. Its Seats are sold and each has a Ticket.

**Payment**:
The charge of a Pending Order at the payment provider, one per Order. Once it has started the Customer can no longer cancel the Order; if the Order cannot become Paid, the charge is voided.

**Grace**:
The short time after a Hold lapses during which a Payment already under way can still make the Order Paid; its Seats stay claimed until it ends. It outlasts one call to the payment provider.

**Orphan charge**:
A charge whose Order is past its Grace and not Paid. It is voided in the background.

**Ticket**:
The proof that a Customer owns one sold Seat of an Event, issued when its Order is Paid. A Seat has at most one valid Ticket. A Ticket stays valid once issued, even when its Event is cancelled.
_Avoid_: Order item

**Seat Cap**:
The most Seats one Customer may own or claim in one Event, counting Seats of Paid Orders and of the Pending Order. Set per Event.
_Avoid_: Quota, limit

### On-sale

**Seat Map**:
The view of an Event's Seats showing which look free. It may lag a little behind: a Seat shown free can already be claimed, and only placing an Order decides.
_Avoid_: Seat chart, availability

**Gated Event**:
An Event whose Seats can be ordered only after Admission. An Admin marks an Event as gated for a hot on-sale.

**Waiting Room**:
The line Customers join to buy Seats of a Gated Event. Those who join before the sale opens get a random place; later arrivals line up in order of arrival. One place per Customer per Event, and a limited number of places per client address per Event.
_Avoid_: Queue, lobby

**Admission**:
The permission, handed out from the Waiting Room at a fixed pace, for one Customer to place an Order for one Gated Event within a short time.

### Measurement

**Ceiling**:
The highest load rate of a stepped scenario at which every service-level rule of the evaluation method still holds. A lower Ceiling says where those rules first break, not by itself that requests are slower.
_Avoid_: Speed, capacity, max throughput

**Goodput**:
Paid Orders per second of a hot on-sale, counted until its Seats sell out, or over the whole sale if they never do.
_Avoid_: Throughput, speed

### People

**Customer**:
A registered person who buys Seats.
_Avoid_: User, buyer, client

**Admin**:
Staff who manage Events and open their sale.
_Avoid_: Organizer, operator
