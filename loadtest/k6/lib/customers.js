import http from 'k6/http';
import { fail } from 'k6';
import { SharedArray } from 'k6/data';
import { loginRequest } from './api.js';

export const PASSWORD = 'loadtest-password';
export const customerEmail = (n) => `loadtest-${n}@loadtest.local`;

// Logs in seeded Customers first..first+count-1 and returns their access tokens.
// Batched in chunks so thousands of BCrypt checks do not open thousands of connections at once.
export function loginCustomers(count, first = 1) {
	const tokens = [];
	for (let start = 0; start < count; start += 100) {
		const emails = Array.from({ length: Math.min(100, count - start) }, (_, i) => customerEmail(first + start + i));
		http.batch(emails.map((email) => loginRequest(email, PASSWORD))).forEach((res, i) => {
			if (res.status !== 200) fail(`login ${emails[i]}: HTTP ${res.status} ${res.body}`);
			const token = res.json('accessToken');
			if (typeof token !== 'string' || token.length === 0) fail(`login ${emails[i]} returned no accessToken`);
			tokens.push(token);
		});
	}
	return tokens;
}

// The tokens tokens.js saved, shared by all VUs instead of copied into each. Call from the init context.
// The default is loadtest/results/tokens.json, where a local tokens.js run writes it. k6 opens a
// relative TOKENS_FILE from this script's directory, not the working directory: pass an absolute path.
export function savedTokens() {
	return new SharedArray('tokens', () => {
		const tokens = JSON.parse(open(__ENV.TOKENS_FILE || import.meta.resolve('../../results/tokens.json')));
		if (!Array.isArray(tokens) || tokens.length === 0) throw new Error('no tokens saved; run k6/tokens.js first');
		return tokens;
	});
}
