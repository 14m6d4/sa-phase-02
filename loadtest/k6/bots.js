// Fairness under a bot mix (#42, API=v2 only): one hot sale of a Gated Event, run as two k6 processes by
// bots.sh, one per ROLE, each VU one Customer account.
//
// - ROLE=human: a person in a browser. Joins the Waiting Room before the sale opens (EARLY_SHARE of them,
//   at a random moment of the PRE_S seconds before OPEN_AT) or after it (spread over SPREAD_S), polls as
//   Retry-After says, then picks 1 or 2 Seats at random among the first BEST free ones, orders and pays.
// - ROLE=bot: one account of a scripted client that runs many accounts from one IP (bots.sh gives each
//   bot client one source IP). Joins the moment the pre-sale window starts, retries a refused join after
//   200 ms, polls every 200 ms whatever Retry-After says, and orders as many Seats as the Seat Cap allows,
//   picked at random among all free Seats so its own accounts do not collide.
//
// Both retry a 409 (Seat taken) with a fresh Seat Map, pay a Pending Order a 409 names, retry a 503, and
// give up DEADLINE_S after arriving or once the Event is sold out. Which Seats each side got is read from
// PostgreSQL afterwards (bots.sh); the counters here say how each journey ended.
//
// Env: ROLE, EVENT_ID, OPEN_AT (epoch ms the sale opens), FIRST_CUSTOMER, CUSTOMERS, EMAIL_PREFIX
// (loadtest- or loadtest-bot-), PRE_S (60), SPREAD_S (30), EARLY_SHARE (0.3), SEAT_CAP (2), BEST (50),
// DEADLINE_S (150).
import http from 'k6/http';
import { fail, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import { API, API_VERSION, loginRequest } from './lib/api.js';
import { PASSWORD } from './lib/customers.js';

if (API_VERSION !== 'v2') throw new Error('bots.js measures phase 2: run it with -e API=v2');

const ROLE = __ENV.ROLE;
if (ROLE !== 'human' && ROLE !== 'bot') throw new Error('ROLE must be human or bot');
const BOT = ROLE === 'bot';
const EVENT_ID = Number(__ENV.EVENT_ID);
const OPEN_AT = Number(__ENV.OPEN_AT);
const FIRST_CUSTOMER = Number(__ENV.FIRST_CUSTOMER);
const CUSTOMERS = Number(__ENV.CUSTOMERS);
const EMAIL_PREFIX = __ENV.EMAIL_PREFIX || 'loadtest-';
const PRE_S = Number(__ENV.PRE_S || 60);
const SPREAD_S = Number(__ENV.SPREAD_S || 30);
const EARLY_SHARE = Number(__ENV.EARLY_SHARE || 0.3);
const SEAT_CAP = Number(__ENV.SEAT_CAP || 2);
const BEST = Number(__ENV.BEST || 50);
const DEADLINE_S = Number(__ENV.DEADLINE_S || 150);
const POLL_S = BOT ? 0.2 : null; // a bot ignores Retry-After

const outcomes = {
	paid: new Counter(`${ROLE}_paid`),
	soldOut: new Counter(`${ROLE}_sold_out`),
	notAdmitted: new Counter(`${ROLE}_not_admitted`),
	gaveUp: new Counter(`${ROLE}_gave_up`),
};
const refusedJoins = new Counter(`${ROLE}_refused_joins`);

export const options = {
	setupTimeout: '600s',
	scenarios: {
		[ROLE]: {
			executor: 'per-vu-iterations',
			vus: CUSTOMERS,
			iterations: 1,
			maxDuration: `${PRE_S + SPREAD_S + DEADLINE_S + 600}s`,
		},
	},
	// Never fail k6 on the numbers: bots.sh reports them.
	thresholds: {},
};

// Access tokens of this role's accounts, logged in 100 at a time (BCrypt) before the pre-sale window.
export function setup() {
	if (!(EVENT_ID > 0 && OPEN_AT > 0 && CUSTOMERS > 0)) fail('EVENT_ID, OPEN_AT and CUSTOMERS are required');
	const tokens = [];
	for (let start = 0; start < CUSTOMERS; start += 100) {
		const emails = Array.from({ length: Math.min(100, CUSTOMERS - start) },
			(_, i) => `${EMAIL_PREFIX}${FIRST_CUSTOMER + start + i}@loadtest.local`);
		http.batch(emails.map((email) => loginRequest(email, PASSWORD))).forEach((res, i) => {
			if (res.status !== 200) fail(`login ${emails[i]}: HTTP ${res.status} ${res.body}`);
			tokens.push(res.json('accessToken'));
		});
	}
	if (Date.now() > OPEN_AT - PRE_S * 1000) console.warn(`${ROLE}: logged in after the pre-sale window began`);
	return { tokens };
}

const auth = (token, extra) => ({ headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...extra } });
const retryAfter = (res) => Math.max(Number(res.headers['Retry-After']) || 1, 0.1);
const wait = (res) => sleep(POLL_S || retryAfter(res));

function sleepUntil(epochMs) {
	const ms = epochMs - Date.now();
	if (ms > 0) sleep(ms / 1000);
}

function arrival() {
	const windowStart = OPEN_AT - PRE_S * 1000;
	if (BOT) return windowStart + Math.random() * 2000;
	return Math.random() < EARLY_SHARE ? windowStart + Math.random() * PRE_S * 1000 : OPEN_AT + Math.random() * SPREAD_S * 1000;
}

// Joins, then polls until admitted; the admission token, or null at the deadline.
function admission(token, deadline) {
	const url = `${API}/events/${EVENT_ID}/waiting-room`;
	let joined = false;
	while (Date.now() < deadline) {
		const res = joined ? http.get(url, auth(token)) : http.post(url, null, auth(token));
		if (!joined) {
			joined = res.status === 202;
			if (!joined) refusedJoins.add(1);
		}
		if (res.status === 200 && res.json('status') === 'ADMITTED') return res.json('admissionToken');
		if (res.status === 202 && res.json('status') === 'ADMITTED') return res.json('admissionToken');
		wait(res);
	}
	return null;
}

function freeSeats() {
	const res = http.get(`${API}/events/${EVENT_ID}/seats`);
	if (res.status !== 200) return null;
	return res.json().flatMap((zone) => zone.seats);
}

function pay(orderId, token, deadline) {
	while (Date.now() < deadline) {
		const res = http.post(`${API}/orders/${orderId}/pay`, null, auth(token));
		if (res.status === 200) return true;
		if (res.status !== 503) return false;
		sleep(retryAfter(res));
	}
	return false;
}

// Orders Seats until Paid, sold out or the deadline; the outcome's name.
function buy(token, admissionToken, deadline) {
	const want = BOT ? SEAT_CAP : 1 + Math.floor(Math.random() * Math.min(2, SEAT_CAP));
	while (Date.now() < deadline) {
		const seats = freeSeats();
		if (seats === null) {
			sleep(1);
			continue;
		}
		const free = seats.filter((s) => s.status === 'AVAILABLE');
		if (free.length === 0) {
			if (seats.every((s) => s.status === 'SOLD')) return 'soldOut';
			sleep(1); // held Seats come back when their Holds lapse
			continue;
		}
		// a person looks at the best Seats; a bot takes any free Seats, spread so its accounts do not collide
		const picked = shuffle(BOT ? free : free.slice(0, BEST)).slice(0, want);
		const res = http.post(`${API}/orders`, JSON.stringify({ eventId: EVENT_ID, seatIds: picked.map((s) => s.id) }),
			auth(token, { 'X-Admission-Token': admissionToken }));
		if (res.status === 201) return pay(res.json('id'), token, deadline) ? 'paid' : 'gaveUp';
		if (res.status === 409 && res.json('orderId')) return pay(res.json('orderId'), token, deadline) ? 'paid' : 'gaveUp';
		if (res.status === 403) return 'notAdmitted'; // the Admission lapsed
		if (res.status !== 409) sleep(res.status === 503 ? retryAfter(res) : 1);
	}
	return 'gaveUp';
}

function shuffle(items) {
	const copy = items.slice();
	for (let i = copy.length - 1; i > 0; i--) {
		const j = Math.floor(Math.random() * (i + 1));
		[copy[i], copy[j]] = [copy[j], copy[i]];
	}
	return copy;
}

export default function ({ tokens }) {
	const token = tokens[__VU - 1];
	const arrived = arrival();
	sleepUntil(arrived);
	const deadline = arrived + DEADLINE_S * 1000;
	const admitted = admission(token, deadline);
	if (admitted === null) {
		outcomes.notAdmitted.add(1);
		return;
	}
	outcomes[buy(token, admitted, deadline)].add(1);
}
