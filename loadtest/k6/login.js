// Login scenario: every iteration logs one seeded Customer in, paying one BCrypt check.
// The other scenarios log in during setup only, so this is the one place login is measured.
import exec from 'k6/execution';
import http from 'k6/http';
import { check } from 'k6';
import { arrivalRate, handleSummary, load, summaryOptions } from './lib/summary.js';
import { field, loginRequest } from './lib/api.js';
import { PASSWORD, customerEmail } from './lib/customers.js';

export { handleSummary };

const CUSTOMERS = 2000;

export const options = {
	...summaryOptions,
	scenarios: { login: arrivalRate() },
};

export default function () {
	const email = customerEmail(1 + (exec.scenario.iterationInTest % CUSTOMERS));
	const res = http.post(...loginRequest(email, PASSWORD, load('POST /auth/login')).slice(1));
	check(res, { 'login returns a token': (r) => r.status === 200 && typeof field(r, 'accessToken') === 'string' });
}
