// Hot on-sale spike: one event of 5,000 seats goes on sale and arrivals ramp in ~10 s to RATE/s.
// 80% of arrivals view the seat map once; 20% are buyers who keep trying to hold a seat in the
// "best seats" area (the first BEST available seats in map order), order it and pay. 10% of
// buyers abandon after the hold, which then expires after the event's 1-minute hold duration.
// The run ends when a buyer sees every seat SOLD (definitive sell-out) or after 10 minutes
// (DURATION shortens the plateau for a smoke run). On API=v2, WAITING_ROOM=1 makes each buyer pass
// the Waiting Room first (the event must be a Gated Event); its wait counts in the end-to-end time.
//
// A buyer's end-to-end time runs from arrival to PAID or definitive sold-out, waits included;
// no outcome in 120 s is a failure. A 429 or 503 is read as "wait" (an admission gate) and
// retried after Retry-After; it is not an error. No break criterion: report.py prints the numbers.
import exec from 'k6/execution';
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { DURATION, RATE, RESULTS_DIR, handleSummary as sharedSummary, load, summaryOptions } from './lib/summary.js';
import {
	admit, claim, claimed, field, findEvents, flatSeats, isServerError, order, pay, seatMap, seatMaps,
} from './lib/api.js';
import { savedTokens } from './lib/customers.js';
import { HOT_SALE_EVENTS, HOT_SALE_SEATS, hotSaleEvent } from './lib/seed.js';

const RUN = Number(__ENV.RUN || 1);
const BEST = Number(__ENV.BEST || 100);
const WAITING_ROOM = __ENV.WAITING_ROOM === '1';
const DEADLINE_MS = 120 * 1000;
const tokens = savedTokens();

const endToEnd = new Trend('e2e_ms', true);
const outcomes = {
	paid: new Counter('outcome_paid'),
	soldOut: new Counter('outcome_sold_out'),
	abandoned: new Counter('outcome_abandoned'),
	timeout: new Counter('outcome_timeout'),
};
const soldOutAfter = new Trend('sold_out_after_s');
const serverErrors = new Counter('server_errors');
const waits = new Counter('gate_waits');
// 409 (seat taken) and the gate's 429/503 are part of the protocol, not failures.
const EXPECTED = http.expectedStatuses({ min: 200, max: 399 }, 409, 429, 503);

export const options = {
	...summaryOptions,
	setupTimeout: '120s',
	scenarios: {
		hot_sale: {
			executor: 'ramping-arrival-rate',
			startRate: 0,
			timeUnit: '1s',
			preAllocatedVUs: Math.max(50, RATE),
			maxVUs: Number(__ENV.MAX_VUS || 4000),
			stages: [{ target: RATE, duration: '10s' }, { target: RATE, duration: __ENV.DURATION ? DURATION : '590s' }],
		},
	},
};

export function setup() {
	if (!(RUN >= 1 && RUN <= HOT_SALE_EVENTS)) fail(`RUN must be 1..${HOT_SALE_EVENTS}`);
	const [event] = findEvents([hotSaleEvent(RUN)]);
	const seats = seatMaps([event.id])[0];
	if (seats.length !== HOT_SALE_SEATS || seats.some((s) => s.status !== 'AVAILABLE')) {
		fail(`${event.name} is not a fresh 5,000-seat event; use another RUN or reseed`);
	}
	return { eventId: event.id, startedAt: Date.now() };
}

function retryAfter(res) {
	if (res.status !== 429 && res.status !== 503) return 0;
	waits.add(1);
	return Math.max(Number(res.headers['Retry-After']) || 1, 0.1);
}

function serverError(res) {
	if (res.status !== 503 && isServerError(res)) serverErrors.add(1);
}

function viewer(eventId) {
	const res = seatMap(eventId, null,
		{ ...load('GET /events/{id}/seats'), responseCallback: EXPECTED, responseType: 'none' });
	serverError(res);
	check(res, { 'viewer gets the seat map': (r) => r.status === 200 || retryAfter(r) > 0 });
}

// What a buyer reads off the seat map: {seat} to try, {soldOut}, or {wait} seconds. A parsed map is megabytes
// and thousands of buyers are in flight, so it must not outlive this call (k6 ran out of memory on #40).
function look(eventId, token, params) {
	const map = seatMap(eventId, token, params);
	serverError(map);
	const wait = retryAfter(map);
	if (wait || map.status !== 200) return { wait: wait || 1 };
	const seats = flatSeats(map);
	const free = seats.filter((s) => s.status === 'AVAILABLE').slice(0, BEST);
	if (free.length > 0) return { seat: free[Math.floor(Math.random() * free.length)] };
	// held seats may come back when their holds expire
	return seats.every((s) => s.status === 'SOLD') ? { soldOut: true } : { wait: 1 };
}

// One buyer's journey; returns its outcome name.
function buyer(eventId, startedAt, token, abandons) {
	const arrived = Date.now();
	const gate = (name) => ({ ...load(name), responseCallback: EXPECTED });
	const admission = WAITING_ROOM ? admit(eventId, token, arrived + DEADLINE_MS, gate) : {};
	if (admission === null) return 'timeout';
	const params = (name) => ({ ...gate(name), ...admission });
	while (Date.now() - arrived < DEADLINE_MS) {
		const { seat, soldOut, wait } = look(eventId, token, params('GET /events/{id}/seats'));
		if (soldOut) {
			soldOutAfter.add((Date.now() - startedAt) / 1000);
			endToEnd.add(Date.now() - arrived);
			return 'soldOut';
		}
		if (wait) {
			sleep(wait);
			continue;
		}
		const held = claim(eventId, seat.id, token, params);
		serverError(held);
		if (held.status === 409) continue; // someone else got it: look again
		if (!claimed(held)) {
			sleep(retryAfter(held) || 1); // a gate, a cap or an error: do not spin
			continue;
		}
		if (abandons) return 'abandoned';
		const placed = order(held, token, params);
		serverError(placed);
		if (placed.status !== 201) continue;
		const paid = pay(field(placed, 'id'), token, params('POST /orders/{id}/pay'));
		serverError(paid);
		if (paid.status === 200 && field(paid, 'status') === 'PAID') {
			endToEnd.add(Date.now() - arrived);
			return 'paid';
		}
	}
	return 'timeout';
}

export default function ({ eventId, startedAt }) {
	const n = exec.scenario.iterationInTest;
	if (n % 5 !== 0) {
		viewer(eventId);
		return;
	}
	const buyerNumber = n / 5;
	const outcome = buyer(eventId, startedAt, tokens[buyerNumber % tokens.length], buyerNumber % 10 === 9);
	outcomes[outcome].add(1);
	// Once sold out every later arrival would only learn that; stop the run.
	if (outcome === 'soldOut') exec.test.abort('sold out');
}

// The event id lets the notebook (or a local psql) run sql/hot-sale.sql for this event.
export function handleSummary(data) {
	const eventId = data.setup_data && data.setup_data.eventId;
	data.hotSale = { run: RUN, eventId, best: BEST };
	return { ...sharedSummary(data), [`${RESULTS_DIR}/hot-sale.json`]: JSON.stringify({ eventId }) };
}
