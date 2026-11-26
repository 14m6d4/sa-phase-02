// Fault-injection load (#41, API=v2 only): a steady book journey (claim a fresh Seat, pay) at RATE/s
// on one Event while faults.sh breaks a part of the system. Each VU is one Customer and, like a real
// client, retries the payment of its own Pending Order after a failed pay (pay is idempotent), so a
// fault does not leave it stuck behind its Pending slot. Every measured request goes to the CSV output
// that faults.sh asks for; fault_report.py computes failures and recovery from it. No thresholds:
// the report judges.
//
// Env: EVENT_ID, FIRST_SEAT, SEATS (contiguous Seat ids of a fresh Event), FIRST_CUSTOMER, CUSTOMERS
// (seeded Customers, one per VU), RATE, DURATION.
import exec from 'k6/execution';
import { fail } from 'k6';
import { Counter } from 'k6/metrics';
import { DURATION, RATE, load, summaryOptions } from './lib/summary.js';
import { API_VERSION, claim, field, pay } from './lib/api.js';
import { loginCustomers } from './lib/customers.js';

if (API_VERSION !== 'v2') throw new Error('fault.js measures phase 2: run it with -e API=v2');

const EVENT_ID = Number(__ENV.EVENT_ID);
const FIRST_SEAT = Number(__ENV.FIRST_SEAT);
const SEATS = Number(__ENV.SEATS);
const FIRST_CUSTOMER = Number(__ENV.FIRST_CUSTOMER || 20001);
const CUSTOMERS = Number(__ENV.CUSTOMERS || 300);
const seatsExhausted = new Counter('seats_exhausted');

export const options = {
	...summaryOptions,
	setupTimeout: '300s',
	scenarios: {
		fault: {
			executor: 'constant-arrival-rate',
			rate: RATE,
			timeUnit: '1s',
			duration: DURATION,
			preAllocatedVUs: Math.min(CUSTOMERS, Math.max(20, RATE * 2)),
			maxVUs: CUSTOMERS,
		},
	},
};

export function setup() {
	if (!(EVENT_ID > 0 && FIRST_SEAT > 0 && SEATS > 0)) fail('EVENT_ID, FIRST_SEAT and SEATS are required');
	return { tokens: loginCustomers(CUSTOMERS, FIRST_CUSTOMER) };
}

// This VU's Pending Order whose pay failed; it pays that one before claiming another Seat.
let unpaid = null;

export default function ({ tokens }) {
	const token = tokens[__VU - 1];
	if (!token) fail(`VU ${__VU} has no Customer`);
	if (unpaid === null) {
		const n = exec.scenario.iterationInTest;
		if (n >= SEATS) {
			seatsExhausted.add(1);
			return;
		}
		const claimed = claim(EVENT_ID, FIRST_SEAT + n, token, load);
		if (claimed.status !== 201) return;
		unpaid = field(claimed, 'id');
	}
	const paid = pay(unpaid, token, load('POST /orders/{id}/pay'));
	// Paid, or no longer payable (its Hold lapsed): either way this Order is done with.
	if (paid.status < 500 && paid.status !== 0) unpaid = null;
}

