// Race scripts for the data-integrity findings I1..I7 of docs/phase-1-findings.md and the Seat claim
// races I8..I13 of #23. RACE picks one; it runs ROUNDS rounds, sequential rounds firing CONCURRENCY
// requests at once (http.batch), timed rounds (I6, I7, I10, I13) one per VU, all at once, since each
// waits out a Hold. A round whose HTTP outcome breaks the rule counts as a violation; the SQL
// invariants then check what PostgreSQL kept (sql/invariants.sql on the baseline, sql/invariants-v2.sql
// plus the payment provider's charges on phase 2, both run by races.sh).
//
//   I1  pay || cancel on one Pending Order        more than one of them succeeds (v2: a pay and a
//                                                  cancel both succeed; a repeated pay answers 200)
//   I2  POST /orders || POST /orders, one Seat     more than one Order created (each is then paid)
//   I3  claims of distinct Seats by one Customer   more claims than the Event's Seat Cap
//   I4  claims on UPCOMING/CANCELLED/ENDED Events  any claim succeeds
//   I5  A orders, releases, B re-claims, A pays    A's pay succeeds or fails server-side
//   I6  A's Pending Order is left to lapse         after Hold + grace + one sweep it is not EXPIRED, or
//                                                  B cannot claim its Seat
//   I7  A pays just after expires_at, B claims     A's pay succeeds, B claims within the grace, or B
//       within the grace and again after it        cannot claim once it has passed and a sweep has run
//                                                  (DB clock only; a first refusal is logged, see I7)
//   I8  overlapping 2-4 Seat Orders, Seats in       two created Orders share a Seat (and no 5xx: no
//       reverse order, by CONCURRENCY Customers    deadlock)
//   I9  ROUNDS pays in flight when sales is killed judged by races.sh after restart + grace: each
//                                                  charge Paid or voided
//   I10 A's pay lands at expires_at + grace while  A paid and B claimed the same Seat
//       B claims the Seat at that boundary
//   I11 Admin cancels the Event || pays || new     after the cancel answered, a pay or a new Order
//       Orders, then pays and Orders again         succeeds; no Pending Order after one sweep (SQL)
//   I12 CONCURRENCY parallel pays of one Order     any answer is not 200 with a Paid Order
//   I13 A's pay lands at expires_at + grace while  the pay's answer disagrees with the Order's final
//       the sweeper ends the Order                 status
//
// I11 reads "no Paid Order in a Cancelled Event" (#23) as "no Order becomes Paid after the cancel":
// cancelling an Event leaves the Orders paid before it Paid.
//
// A claim is a hold on API=v1 and a one-Seat POST /orders on v2 (lib/api.js); on v2, I2 sends the
// concurrent orders for one Seat and "releases" in I5 cancels A's Order. I6..I13 exist on v2 only and
// run from races.sh, which creates their Events (EVENTS_FILE), passes ADMIN_TOKEN and starts the stack
// with loadtest/races.yml: grace GRACE_S (1 s) shorter than the provider's latency (1.2 s), so a pay
// started just before expires_at (PAY_LEAD_MIN_MS..PAY_LEAD_MAX_MS) completes at the grace boundary.
// Each round uses its own Customers (tokens[round], or a pair), so Pending slots and Seat Caps of one
// round do not decide the next.
//
// Every race except I9 also counts server errors (lib/api.js isServerError): none is allowed.
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import { handleSummary as sharedSummary } from './lib/summary.js';
import {
	API_VERSION, cancelRequest, claim, claimRequest, claimed, eventStatusRequest, field, findEvents, getOrder,
	isServerError, order, orderRequest, orderSeatsRequest, pay, payRequest, release, seatMaps,
} from './lib/api.js';
import { savedTokens } from './lib/customers.js';

const RACE = __ENV.RACE || 'I1';
const ROUNDS = Number(__ENV.ROUNDS || 100);
const CONCURRENCY = Number(__ENV.CONCURRENCY || 20);
const GRACE_MS = 1000 * Number(__ENV.GRACE_S || 1);
const PAY_LEAD_MIN_MS = Number(__ENV.PAY_LEAD_MIN_MS || 50);
const PAY_LEAD_MAX_MS = Number(__ENV.PAY_LEAD_MAX_MS || 450);
// The sweeper and the voider run every second.
const SWEEP_MS = 2500;
// Baseline Events of seed.sql, found by name; races.sh writes [{id, seatCap, seats}] for phase 2.
const EVENTS = {
	I1: ['Loadtest Race I1'],
	I2: ['Loadtest Race I2'],
	I3: ['Loadtest Race I3'],
	I4: ['Loadtest Race I4 UPCOMING', 'Loadtest Race I4 CANCELLED', 'Loadtest Race I4 ENDED'],
	I5: ['Loadtest Race I5'],
};
const RACE_NAMES = ['I1', 'I2', 'I3', 'I4', 'I5', 'I6', 'I7', 'I8', 'I9', 'I10', 'I11', 'I12', 'I13'];
const TIMED = ['I6', 'I7', 'I10', 'I13'];
// Timed rounds each run in their own VU; starting them STAGGER_MS apart keeps a few pays in flight at once, so a
// round tests its race rather than how sales sheds ROUNDS simultaneous pays to a provider answering in 1.2 s.
const STAGGER_MS = Number(__ENV.STAGGER_MS || 300);
if (!RACE_NAMES.includes(RACE)) throw new Error(`RACE must be one of ${RACE_NAMES.join(', ')}; got ${RACE}`);
if (!EVENTS[RACE] && API_VERSION !== 'v2') throw new Error(`${RACE} exists on API=v2 only`);
const GIVEN_EVENTS = __ENV.EVENTS_FILE ? JSON.parse(open(__ENV.EVENTS_FILE)) : null;
if (!GIVEN_EVENTS && !EVENTS[RACE]) throw new Error(`${RACE} needs EVENTS_FILE: run it with races.sh`);

const tokens = savedTokens();
const rounds = new Counter('race_rounds');
const violations = new Counter('race_violations');
const serverErrors = new Counter('server_errors');

// 4xx answers are the point of most rounds; server errors are counted by countServerErrors.
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 499 }));

const batch = Math.max(CONCURRENCY, RACE === 'I9' ? ROUNDS : 0);
export const options = {
	setupTimeout: '300s',
	batch,
	batchPerHost: batch,
	summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
	scenarios: {
		[RACE]: TIMED.includes(RACE)
			? { executor: 'per-vu-iterations', vus: ROUNDS, iterations: 1, maxDuration: '10m' }
			: { executor: 'per-vu-iterations', vus: 1, iterations: RACE === 'I9' ? 1 : ROUNDS, maxDuration: '30m' },
	},
};

// Seats per Event and Customers a run of RACE uses.
function needs() {
	const perRound = { I3: CONCURRENCY, I8: 4 }[RACE] || 1;
	const seats = RACE === 'I4' ? CONCURRENCY * Math.ceil(ROUNDS / 3) : RACE === 'I11' ? 15 : ROUNDS * perRound;
	const customers = { I4: 1, I8: CONCURRENCY, I11: 15 }[RACE]
		|| (['I5', 'I6', 'I7', 'I10'].includes(RACE) ? 2 * ROUNDS : ROUNDS);
	return { seats, customers };
}

export function setup() {
	const { seats: needed, customers } = needs();
	if (tokens.length < customers) fail(`${RACE} needs ${customers} Customers' tokens, got ${tokens.length}`);
	let events = GIVEN_EVENTS;
	if (!events) {
		const found = findEvents(EVENTS[RACE]);
		// Only seats no earlier run touched, so a race can be rerun on the same seed.
		const free = seatMaps(found.map((e) => e.id))
			.map((map) => map.filter((seat) => seat.status === 'AVAILABLE').map((seat) => seat.id));
		events = found.map((e, i) => ({ id: e.id, seatCap: e.maxSeatsPerUser, seats: free[i] }));
	}
	if (events.some((e) => e.seats.length < needed)) fail(`${RACE} needs ${needed} seats per event`);
	if (RACE === 'I11' && events.length < ROUNDS) fail(`I11 needs an Event per round: ${ROUNDS}`);
	const data = { events, admin: __ENV.ADMIN_TOKEN };
	if (RACE === 'I9') data.orders = placeAll(events[0]);
	return data;
}

function count(responses, status) {
	return responses.filter((r) => r.status === status).length;
}

function countServerErrors(...responses) {
	const n = responses.filter(isServerError).length;
	if (n) serverErrors.add(n);
}

const pair = (round) => [tokens[2 * round], tokens[2 * round + 1]];
const expiry = (res) => Date.parse(field(res, 'expiresAt'));
// Re-checks after each sleep: a wall clock stepped back during a long sleep (WSL2, #95) would wake it early.
const waitUntil = (ms) => { while (Date.now() < ms) sleep((ms - Date.now()) / 1000); };
// How long before expires_at a pay starts, so it completes on either side of expires_at + grace.
const payLead = () => PAY_LEAD_MIN_MS + Math.random() * (PAY_LEAD_MAX_MS - PAY_LEAD_MIN_MS);

// A Customer's fresh PENDING order on one seat, or null (counted as a failed check).
function pendingOrder(event, seatId, token) {
	const placed = placeOrder(event, seatId, token);
	return placed === null ? null : field(placed, 'id');
}

// The response that placed it, or null.
function placeOrder(event, seatId, token) {
	const held = claim(event.id, seatId, token);
	const placed = claimed(held) ? order(held, token) : held;
	countServerErrors(placed);
	return check(placed, { 'setup: PENDING order': (r) => r.status === 201 }) ? placed : null;
}

// I9: a Pending Order of tokens[round] on seats[round] for every round, in one batch.
function placeAll(event) {
	const requests = Array.from({ length: ROUNDS }, (_, round) => claimRequest(event.id, event.seats[round], tokens[round]));
	// CONCURRENCY at a time: a cold sales sheds ROUNDS simultaneous claims, and setup races nothing
	const responses = [];
	for (let i = 0; i < ROUNDS; i += CONCURRENCY) responses.push(...http.batch(requests.slice(i, i + CONCURRENCY)));
	if (responses.some((r) => r.status !== 201)) fail('I9: could not place every Pending Order');
	return responses.map((r, round) => ({ id: field(r, 'id'), token: tokens[round] }));
}

function shuffled(items) {
	const copy = [...items];
	for (let i = copy.length - 1; i > 0; i--) {
		const j = Math.floor(Math.random() * (i + 1));
		[copy[i], copy[j]] = [copy[j], copy[i]];
	}
	return copy;
}

const RACES = {
	I1({ events: [event] }, round) {
		const token = tokens[round];
		const orderId = pendingOrder(event, event.seats[round], token);
		if (orderId === null) return null;
		const responses = http.batch(Array.from({ length: CONCURRENCY }, (_, i) =>
			(i % 2 ? cancelRequest(orderId, token) : payRequest(orderId, token))));
		countServerErrors(...responses);
		// v2: paying a Paid Order again answers 200 with it, so only a pay and a cancel both succeeding break the rule
		if (API_VERSION === 'v2') return count(responses, 200) > 0 && count(responses, 204) > 0;
		return count(responses, 200) + count(responses, 204) > 1;
	},
	I2({ events: [event] }, round) {
		const token = tokens[round];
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
		const [a, b] = pair(round);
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
	I6({ events: [event] }, round) {
		const [a, b] = pair(round);
		const seatId = event.seats[round];
		const placed = placeOrder(event, seatId, a);
		if (placed === null) return null;
		waitUntil(expiry(placed) + GRACE_MS + SWEEP_MS);
		const lapsed = getOrder(field(placed, 'id'), a);
		const reclaimed = claim(event.id, seatId, b);
		countServerErrors(lapsed, reclaimed);
		return field(lapsed, 'status') !== 'EXPIRED' || !claimed(reclaimed);
	},
	I7({ events: [event] }, round) {
		const [a, b] = pair(round);
		const seatId = event.seats[round];
		const placed = placeOrder(event, seatId, a);
		if (placed === null) return null;
		const expiresAt = expiry(placed);
		waitUntil(expiresAt + 250);
		const [paid, early] = http.batch([payRequest(field(placed, 'id'), a), claimRequest(event.id, seatId, b)]);
		waitUntil(expiresAt + GRACE_MS + 300);
		let late = claim(event.id, seatId, b);
		if (!claimed(late)) {
			// A claim skips a Seat whose row is locked (#23), as it is while the sweeper ends A's Order: one more
			// claim after that sweep tells a passing lock from a Seat that stays taken.
			console.warn(`I7 round ${round}: late claim refused once: ${late.status} ${late.body}`);
			waitUntil(expiresAt + GRACE_MS + SWEEP_MS);
			late = claim(event.id, seatId, b);
		}
		countServerErrors(paid, early, late);
		return paid.status === 200 || claimed(early) || !claimed(late);
	},
	I8({ events: [event] }, round) {
		const window = event.seats.slice(4 * round, 4 * round + 4);
		const requests = Array.from({ length: CONCURRENCY }, (_, i) => {
			const seats = shuffled(window).slice(0, 2 + (i % 3)).sort((x, y) => x - y);
			return orderSeatsRequest(event.id, i % 2 ? seats.reverse() : seats, tokens[i]);
		});
		const responses = http.batch(requests);
		countServerErrors(...responses);
		const created = responses.map((r, i) => [r, i]).filter(([r]) => r.status === 201);
		const owned = created.flatMap(([r]) => field(r, 'items').map((item) => item.seatId));
		// Free the Customers' Pending slots for the next round.
		countServerErrors(...http.batch(created.map(([r, i]) => cancelRequest(field(r, 'id'), tokens[i]))));
		return new Set(owned).size !== owned.length;
	},
	I9({ orders }) {
		console.log('I9: paying'); // races.sh kills sales on this line, while the pays wait on the provider
		http.batch(orders.map((o) => payRequest(o.id, o.token)));
		rounds.add(orders.length);
		return null; // races.sh judges it after the restart and the grace
	},
	async I10({ events: [event] }, round) {
		const [a, b] = pair(round);
		const seatId = event.seats[round];
		const placed = placeOrder(event, seatId, a);
		if (placed === null) return null;
		const expiresAt = expiry(placed);
		waitUntil(expiresAt - payLead());
		const paying = http.asyncRequest(...payRequest(field(placed, 'id'), a));
		waitUntil(expiresAt + GRACE_MS + (Math.random() - 0.5) * 300);
		const taken = claim(event.id, seatId, b);
		const paid = await paying;
		countServerErrors(paid, taken);
		return paid.status === 200 && claimed(taken);
	},
	I11({ events, admin }, round) {
		const event = events[round];
		const seat = (i) => event.seats[i];
		const holders = [0, 1, 2, 3, 4].map((i) => ({ i, placed: placeOrder(event, seat(i), tokens[i]) }))
			.filter((h) => h.placed !== null);
		const pays = (hs) => hs.map((h) => payRequest(field(h.placed, 'id'), tokens[h.i]));
		const claims = (from) => [0, 1, 2, 3, 4].map((k) => claimRequest(event.id, seat(from + k), tokens[from + k]));
		const [cancelled, ...first] = http.batch([eventStatusRequest(event.id, 'CANCELLED', admin), ...pays(holders), ...claims(5)]);
		countServerErrors(cancelled, ...first);
		if (!check(cancelled, { 'setup: Event cancelled': (r) => r.status === 200 })) return null;
		const unpaid = holders.filter((_, k) => first[k].status !== 200);
		const second = http.batch([...pays(unpaid), ...claims(10)]);
		countServerErrors(...second);
		return second.some((r) => r.status === 200 || r.status === 201);
	},
	I12({ events: [event] }, round) {
		const token = tokens[round];
		const orderId = pendingOrder(event, event.seats[round], token);
		if (orderId === null) return null;
		const responses = http.batch(Array.from({ length: CONCURRENCY }, () => payRequest(orderId, token)));
		countServerErrors(...responses);
		return responses.some((r) => r.status !== 200 || field(r, 'status') !== 'PAID');
	},
	I13({ events: [event] }, round) {
		const token = tokens[round];
		const placed = placeOrder(event, event.seats[round], token);
		if (placed === null) return null;
		const expiresAt = expiry(placed);
		waitUntil(expiresAt - payLead());
		const paid = pay(field(placed, 'id'), token);
		waitUntil(expiresAt + GRACE_MS + SWEEP_MS);
		const final = getOrder(field(placed, 'id'), token);
		countServerErrors(paid, final);
		return (paid.status === 200) !== (field(final, 'status') === 'PAID');
	},
};

export default async function (data) {
	const round = TIMED.includes(RACE) ? __VU - 1 : __ITER;
	if (TIMED.includes(RACE)) sleep((round * STAGGER_MS) / 1000);
	const violated = await RACES[RACE](data, round);
	if (violated === null) return; // the round could not be set up (its failed check shows it), or I9
	rounds.add(1);
	if (violated) violations.add(1);
}

export function handleSummary(data) {
	data.race = { race: RACE, rounds: ROUNDS, concurrency: CONCURRENCY };
	return sharedSummary(data);
}
