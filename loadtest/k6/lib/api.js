// The ticketing API as the scenarios use it. Every helper takes the request params
// (LOAD tags, responseCallback) so callers decide what is measured.
import http from 'k6/http';
import { fail, sleep } from 'k6';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const API = `${BASE_URL}/api/v1`;
// Which contract the service speaks: v1 is the phase 1 baseline (a Hold, then an Order from it),
// v2 is phase 2 (docs/api/openapi.yaml: one POST /orders claims the Seats). Scenarios use claim,
// order and release below, so the same user journey runs on both.
export const API_VERSION = __ENV.API || 'v1';
if (API_VERSION !== 'v1' && API_VERSION !== 'v2') throw new Error(`API must be v1 or v2; got ${API_VERSION}`);
const V2 = API_VERSION === 'v2';
const JSON_TYPE = { 'Content-Type': 'application/json' };

// The params with extra headers and, when token is given, the Authorization header added.
function withAuth(params, token, extra) {
	const headers = { ...(params && params.headers), ...extra };
	if (token) headers.Authorization = `Bearer ${token}`;
	return { ...params, headers };
}

// Seeded events by their unique names, in the order given; fails the run when one is missing.
// Searches by name rather than paging the list: the list has no stable order.
export function findEvents(names) {
	const responses = http.batch(names.map((name) => ['GET',
		`${API}/events?search=${encodeURIComponent(name)}&size=50`]));
	return responses.map((res, i) => {
		if (res.status !== 200) fail(`GET events named ${names[i]}: HTTP ${res.status} ${res.body}`);
		const matches = res.json('content').filter((event) => event.name === names[i]);
		if (matches.length !== 1) fail(`expected one event named ${names[i]}, found ${matches.length}; was seed.sql run?`);
		return matches[0];
	});
}

export const seatMapUrl = (eventId) => `${API}/events/${eventId}/seats`;

// The seat map as one flat list in the API's order: [{id, zone, rowIndex, seatNumber, status}].
export function flatSeats(res) {
	return res.json().flatMap((zone) => zone.seats.map((seat) => ({ ...seat, zone: zone.name })));
}

export function seatMap(eventId, token, params) {
	return http.get(seatMapUrl(eventId), withAuth(params, token));
}

// Seat maps of many events, outside the measured requests; fails on any error.
export function seatMaps(eventIds) {
	const responses = http.batch(eventIds.map((id) => ['GET', seatMapUrl(id)]));
	return responses.map((res, i) => {
		if (res.status !== 200) fail(`GET seats of event ${eventIds[i]}: HTTP ${res.status} ${res.body}`);
		return flatSeats(res);
	});
}

export function holdRequest(eventId, seatId, token, params) {
	return ['POST', `${API}/events/${eventId}/seats/${seatId}/hold`, null, withAuth(params, token)];
}

export function hold(eventId, seatId, token, params) {
	return http.post(...holdRequest(eventId, seatId, token, params).slice(1));
}

export function releaseHold(eventId, seatId, token, params) {
	return http.del(`${API}/events/${eventId}/seats/${seatId}/hold`, null, withAuth(params, token));
}

export function orderRequest(holdId, token, params) {
	return ['POST', `${API}/orders`, JSON.stringify({ holdId }), withAuth(params, token, JSON_TYPE)];
}

export function createOrder(holdId, token, params) {
	return http.post(...orderRequest(holdId, token, params).slice(1));
}

// Claiming a Seat for a Customer: v1 holds it (200), v2 places the Pending Order that claims it (201).
// tagged(name) gives the params of a request named name, so each version keeps its own series.
const CLAIM_NAME = V2 ? 'POST /orders' : 'POST /events/{id}/seats/{id}/hold';
const noParams = () => undefined;

export function claimRequest(eventId, seatId, token, tagged = noParams) {
	if (!V2) return holdRequest(eventId, seatId, token, tagged(CLAIM_NAME));
	return orderSeatsRequest(eventId, [seatId], token, tagged(CLAIM_NAME));
}

// v2 only: one Pending Order claiming all of seatIds.
export function orderSeatsRequest(eventId, seatIds, token, params) {
	return ['POST', `${API}/orders`, JSON.stringify({ eventId, seatIds }), withAuth(params, token, JSON_TYPE)];
}

export function getOrder(orderId, token, params) {
	return http.get(`${API}/orders/${orderId}`, withAuth(params, token));
}

// v2 only: an Admin changes an Event's status (UPCOMING, ON_SALE, CANCELLED).
export function eventStatusRequest(eventId, status, adminToken, params) {
	return ['PATCH', `${API}/admin/events/${eventId}`, JSON.stringify({ status }), withAuth(params, adminToken, JSON_TYPE)];
}

export function claim(eventId, seatId, token, tagged = noParams) {
	const [method, url, body, params] = claimRequest(eventId, seatId, token, tagged);
	return http.request(method, url, body, params);
}

export const claimed = (res) => res.status === (V2 ? 201 : 200);

// The Pending Order of a successful claim: v1 orders the Hold (201), v2 already has it (no request).
export function order(claimRes, token, tagged = noParams) {
	return V2 ? claimRes : createOrder(field(claimRes, 'id'), token, tagged('POST /orders'));
}

// Gives a claim up so another Customer can take the Seat: v1 releases the Hold, v2 cancels the Order.
export function release(eventId, seatId, orderId, token, params) {
	return V2 ? http.del(...cancelRequest(orderId, token, params).slice(1)) : releaseHold(eventId, seatId, token, params);
}

// Gives up an Order whose payment failed, so its Customer can claim again: v2 allows one Pending Order
// per Customer and Event, which would refuse that Customer's claims there until it expires; v1 needs
// nothing. Not tagged as load: the failed payment is what the step counts.
export function abandon(orderId, token) {
	if (V2 && orderId) http.del(...cancelRequest(orderId, token, { tags: { name: 'DELETE /orders/{id}' } }).slice(1));
}

// The Waiting Room step of a Gated Event (v2 only): joins, then polls until Admission. Returns the
// params of the Order request (the admission token as a header), or null when deadline (ms since
// epoch) passes first. 429 and 503 mean wait, as in hot-sale.js.
export function admit(eventId, token, deadline, tagged = noParams) {
	if (!V2) throw new Error('the Waiting Room exists only in API=v2');
	const url = `${API}/events/${eventId}/waiting-room`;
	let joined = false;
	while (Date.now() < deadline) {
		const res = joined
			? http.get(url, withAuth(tagged('GET /events/{id}/waiting-room'), token))
			: http.post(url, null, withAuth(tagged('POST /events/{id}/waiting-room'), token));
		if (!joined) joined = res.status === 202;
		else if (res.status === 200 && field(res, 'status') === 'ADMITTED') {
			return { headers: { 'X-Admission-Token': field(res, 'admissionToken') } };
		}
		sleep(Math.max(Number(res.headers['Retry-After']) || 1, 0.1));
	}
	return null;
}

export function payRequest(orderId, token, params) {
	return ['POST', `${API}/orders/${orderId}/pay`, null, withAuth(params, token)];
}

export function pay(orderId, token, params) {
	return http.post(...payRequest(orderId, token, params).slice(1));
}

export function cancelRequest(orderId, token, params) {
	return ['DELETE', `${API}/orders/${orderId}`, null, withAuth(params, token)];
}

export function loginRequest(email, password, params) {
	return ['POST', `${API}/auth/login`, JSON.stringify({ email, password }), withAuth(params, null, JSON_TYPE)];
}

// A server-side failure: 5xx, no response, or - on a request with a valid token - 401. The phase 1
// service forwards unhandled exceptions to /error, which Spring Security guards, so a 500 reaches
// the client as an empty 401. Scenarios only send tokens that are valid for the whole run.
export function isServerError(res) {
	return res.status >= 500 || res.status === 0 || (res.status === 401 && Boolean(res.request.headers.Authorization));
}

// The JSON field of a response, or undefined when the body is not that JSON.
export function field(res, name) {
	try {
		return res.json(name);
	} catch (_) {
		return undefined;
	}
}
