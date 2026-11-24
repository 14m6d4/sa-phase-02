// Race scripts for the data-integrity findings I1..I5 of docs/phase-1-findings.md.
// RACE picks one; each runs ROUNDS rounds, and a round fires CONCURRENCY requests at once
// (http.batch) at a fresh seat. A round whose HTTP outcome breaks the rule counts as a violation;
// sql/invariants.sql then checks what PostgreSQL kept.
//
//   I1  pay || cancel on one PENDING order       more than one of them succeeds
//   I2  POST /orders || POST /orders, one hold   more than one order created (each is then paid)
//   I3  claims of distinct seats by one Customer more claims than the Event's Seat Cap
//   I4  claims on UPCOMING/CANCELLED/ENDED events any claim succeeds
//   I5  A orders, releases, B re-claims, A pays  A's pay succeeds or fails server-side
//
// A claim is a hold on API=v1 and a one-Seat POST /orders on v2 (lib/api.js); on v2, I2 sends the
// concurrent orders for one Seat and "releases" in I5 cancels A's Order.
//
// Every race also counts server errors (lib/api.js isServerError): none is allowed.
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';
import { handleSummary as sharedSummary } from './lib/summary.js';
import {
	API_VERSION, cancelRequest, claim, claimRequest, claimed, field, findEvents, isServerError, order, orderRequest, pay,
	payRequest, release, seatMaps,
} from './lib/api.js';
import { savedTokens } from './lib/customers.js';

const RACE = __ENV.RACE || 'I1';
const ROUNDS = Number(__ENV.ROUNDS || 100);
const CONCURRENCY = Number(__ENV.CONCURRENCY || 20);
const EVENTS = {
	I1: ['Loadtest Race I1'],
	I2: ['Loadtest Race I2'],
	I3: ['Loadtest Race I3'],
	I4: ['Loadtest Race I4 UPCOMING', 'Loadtest Race I4 CANCELLED', 'Loadtest Race I4 ENDED'],
	I5: ['Loadtest Race I5'],
};
if (!EVENTS[RACE]) throw new Error(`RACE must be one of ${Object.keys(EVENTS).join(', ')}; got ${RACE}`);

const tokens = savedTokens();
const rounds = new Counter('race_rounds');
const violations = new Counter('race_violations');
const serverErrors = new Counter('server_errors');

// 4xx answers are the point of most rounds; server errors are counted by countServerErrors.
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 499 }));

export const options = {
	setupTimeout: '120s',
	batch: CONCURRENCY,
	batchPerHost: CONCURRENCY,
	summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
	scenarios: { [RACE]: { executor: 'per-vu-iterations', vus: 1, iterations: ROUNDS, maxDuration: '30m' } },
};

export function setup() {
	const events = findEvents(EVENTS[RACE]);
	const needed = RACE === 'I3' || RACE === 'I4' ? CONCURRENCY * Math.ceil(ROUNDS / events.length) : ROUNDS;
	// Only seats no earlier run touched, so a race can be rerun on the same seed.
	const seats = seatMaps(events.map((e) => e.id))
		.map((map) => map.filter((seat) => seat.status === 'AVAILABLE').map((seat) => seat.id));
	if (seats.some((ids) => ids.length < needed)) fail(`${RACE} needs ${needed} seats per event`);
	if (RACE === 'I3' && tokens.length < ROUNDS) fail(`I3 needs a fresh Customer per round: ${ROUNDS} tokens`);
	return { events: events.map((e, i) => ({ id: e.id, seatCap: e.maxSeatsPerUser, seats: seats[i] })) };
}

function count(responses, status) {
	return responses.filter((r) => r.status === status).length;
}

function countServerErrors(...responses) {
	const n = responses.filter(isServerError).length;
	if (n) serverErrors.add(n);
}

// A Customer's fresh PENDING order on one seat, or null (counted as a failed check).
function pendingOrder(event, seatId, token) {
	const held = claim(event.id, seatId, token);
	const placed = claimed(held) ? order(held, token) : held;
	countServerErrors(placed);
	return check(placed, { 'setup: PENDING order': (r) => r.status === 201 }) ? field(placed, 'id') : null;
}

const RACES = {
	I1({ events: [event] }, round) {
		const token = tokens[0];
		const orderId = pendingOrder(event, event.seats[round], token);
		if (orderId === null) return null;
		const responses = http.batch(Array.from({ length: CONCURRENCY }, (_, i) =>
			(i % 2 ? cancelRequest(orderId, token) : payRequest(orderId, token))));
		countServerErrors(...responses);
		return count(responses, 200) + count(responses, 204) > 1;
	},
	I2({ events: [event] }, round) {
		const token = tokens[0];
		const seatId = event.seats[round];
		let request = () => claimRequest(event.id, seatId, token);
		if (API_VERSION === 'v1') {
			const held = claim(event.id, seatId, token);
			if (!check(held, { 'setup: hold': claimed })) return null;
			request = () => orderRequest(field(held, 'id'), token);
		}
		const responses = http.batch(Array.from({ length: CONCURRENCY }, request));
		countServerErrors(...responses);
		const created = responses.filter((r) => r.status === 201);
		// Paying every duplicate shows the cost: one seat, several tickets.
		created.forEach((r) => countServerErrors(pay(field(r, 'id'), token)));
		return created.length > 1;
	},
	I3({ events: [event] }, round) {
		const token = tokens[round];
		const seats = event.seats.slice(round * CONCURRENCY, (round + 1) * CONCURRENCY);
		const responses = http.batch(seats.map((seatId) => claimRequest(event.id, seatId, token)));
		countServerErrors(...responses);
		return responses.filter(claimed).length > event.seatCap;
	},
	I4({ events }, round) {
		const event = events[round % events.length];
		const first = Math.floor(round / events.length) * CONCURRENCY;
		const seats = event.seats.slice(first, first + CONCURRENCY);
		const responses = http.batch(seats.map((seatId) => claimRequest(event.id, seatId, tokens[0])));
		countServerErrors(...responses);
		return responses.some(claimed);
	},
	I5({ events: [event] }, round) {
		const [a, b] = tokens;
		const seatId = event.seats[round];
		const orderId = pendingOrder(event, seatId, a);
		if (orderId === null) return null;
		const released = release(event.id, seatId, orderId, a);
		const reheld = claim(event.id, seatId, b);
		countServerErrors(released, reheld);
		if (!check(reheld, { 'setup: B re-claims the released seat': claimed })) return null;
		const paid = pay(orderId, a);
		countServerErrors(paid);
		return paid.status === 200 || isServerError(paid);
	},
};

export default function (data) {
	const violated = RACES[RACE](data, __ITER);
	if (violated === null) return; // the round could not be set up; its failed check shows it
	rounds.add(1);
	if (violated) violations.add(1);
}

export function handleSummary(data) {
	data.race = { race: RACE, rounds: ROUNDS, concurrency: CONCURRENCY };
	return sharedSummary(data);
}
