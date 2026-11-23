// Book scenario: each VU is its own Customer and every iteration holds, orders and pays
// its own seat, so iterations never contend (contention.js and hot-sale.js do).
import exec from 'k6/execution';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';
import { MAX_VUS, arrivalRate, handleSummary, load, summaryOptions } from './lib/summary.js';
import { createOrder, field, findEvents, hold, pay, seatMaps } from './lib/api.js';
import { savedTokens } from './lib/customers.js';
import { BOOK_EVENTS, SEATS_PER_BOOK_EVENT, bookEvent } from './lib/seed.js';

export { handleSummary };

// Slots the earlier steps of this capacity run may have used; the notebook passes it with -e.
const SLOT_OFFSET = Number(__ENV.SLOT_OFFSET || 0);
const tokens = savedTokens();
// Iterations that found no unused seat: the step ran out of seed, it did not break.
const seatsExhausted = new Counter('seats_exhausted');

export const options = {
	...summaryOptions,
	setupTimeout: '300s',
	scenarios: { book: arrivalRate(Math.min(tokens.length, MAX_VUS)) },
};

// Slot n is seat n % 1000 of book event n / 1000. Seat ids of one event are contiguous
// (seed.sql inserts them in order), so each event travels as its id and first seat id.
export function setup() {
	const events = findEvents(Array.from({ length: BOOK_EVENTS }, (_, i) => bookEvent(i + 1)));
	const maps = seatMaps(events.map((e) => e.id));
	return {
		events: events.map((event, i) => {
			const ids = maps[i].map((seat) => seat.id);
			if (ids.length !== SEATS_PER_BOOK_EVENT || ids.some((id, j) => id !== ids[0] + j)) {
				fail(`seats of ${event.name} are not ${SEATS_PER_BOOK_EVENT} contiguous ids; reseed a fresh database`);
			}
			return { id: event.id, firstSeat: ids[0] };
		}),
	};
}

export default function ({ events }) {
	const token = tokens[__VU - 1];
	if (!token) fail(`VU ${__VU} has no Customer`);
	const slot = SLOT_OFFSET + exec.scenario.iterationInTest;
	const event = events[Math.floor(slot / SEATS_PER_BOOK_EVENT)];
	if (!event) {
		seatsExhausted.add(1);
		return;
	}
	const seatId = event.firstSeat + (slot % SEATS_PER_BOOK_EVENT);

	const held = hold(event.id, seatId, token, load('POST /events/{id}/seats/{id}/hold'));
	if (!check(held, { 'hold is 200': (r) => r.status === 200 && field(r, 'status') === 'ACTIVE' })) return;
	const order = createOrder(field(held, 'id'), token, load('POST /orders'));
	if (!check(order, { 'order is 201 PENDING': (r) => r.status === 201 && field(r, 'status') === 'PENDING' })) return;
	const paid = pay(field(order, 'id'), token, load('POST /orders/{id}/pay'));
	check(paid, { 'pay is 200 PAID': (r) => r.status === 200 && field(r, 'status') === 'PAID' });
}
