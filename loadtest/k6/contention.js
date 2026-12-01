// Contention scenario: all VUs try to claim (lib/api.js) one of the same ten seats of a fresh event
// per step. Claims stay, so after the first ten winners nearly every attempt meets a claimed seat (or,
// on v2, its Customer's Pending Order): 409 is expected.
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';
import { MAX_VUS, RESULTS_DIR, arrivalRate, handleSummary as sharedSummary, load, summaryOptions } from './lib/summary.js';
import { claim, claimed, findEvents, isServerError, seatMaps } from './lib/api.js';
import { savedTokens } from './lib/customers.js';
import { CONTENTION_EVENTS, contentionEvent } from './lib/seed.js';

const tokens = savedTokens();
const holdsWon = new Counter('holds_won');
const seatConflicts = new Counter('seat_conflicts');
const serverErrors = new Counter('server_errors');
const CLAIM_STATUSES = http.expectedStatuses(200, 201, 409);

export const options = {
	...summaryOptions,
	scenarios: { contention: arrivalRate(Math.min(tokens.length, MAX_VUS)) },
};

export function setup() {
	const step = Number(__ENV.STEP || 0);
	if (!Number.isInteger(step) || step < 0 || step >= CONTENTION_EVENTS) {
		fail(`STEP must be 0..${CONTENTION_EVENTS - 1}; got ${__ENV.STEP}`);
	}
	const [event] = findEvents([contentionEvent(step + 1)]);
	const seats = seatMaps([event.id])[0];
	if (seats.some((seat) => seat.status !== 'AVAILABLE')) fail(`${event.name} was used by an earlier step`);
	return { eventId: event.id, seatIds: seats.map((seat) => seat.id) };
}

export default function ({ eventId, seatIds }) {
	const token = tokens[__VU - 1];
	if (!token) fail(`VU ${__VU} has no Customer`);
	// Shifted by VU: with __ITER alone the first VU in turn wins all ten Seats, reaches the Event's Seat Cap
	// and then gets a 400 from the baseline on every attempt.
	const res = claim(eventId, seatIds[(__VU + __ITER) % seatIds.length], token,
		(name) => ({ ...load(name), responseCallback: CLAIM_STATUSES }));
	if (claimed(res)) holdsWon.add(1);
	else if (res.status === 409) seatConflicts.add(1);
	else if (isServerError(res)) serverErrors.add(1);
	check(res, { 'claim won or 409': (r) => claimed(r) || r.status === 409 });
}

// The event id lets the notebook check holds_won against the holds PostgreSQL kept.
export function handleSummary(data) {
	const eventId = data.setup_data && data.setup_data.eventId;
	return { ...sharedSummary(data), [`${RESULTS_DIR}/contention.json`]: JSON.stringify({ eventId }) };
}
