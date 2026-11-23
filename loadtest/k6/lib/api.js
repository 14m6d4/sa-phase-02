// The ticketing API as the scenarios use it. Every helper takes the request params
// (LOAD tags, responseCallback) so callers decide what is measured.
import http from 'k6/http';
import { fail } from 'k6';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const API = `${BASE_URL}/api/v1`;
const JSON_TYPE = { 'Content-Type': 'application/json' };

function withAuth(params, token) {
	const headers = { ...(params && params.headers) };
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
	return ['POST', `${API}/orders`, JSON.stringify({ holdId }),
		withAuth({ ...params, headers: JSON_TYPE }, token)];
}

export function createOrder(holdId, token, params) {
	return http.post(...orderRequest(holdId, token, params).slice(1));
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
	return ['POST', `${API}/auth/login`, JSON.stringify({ email, password }),
		{ ...params, headers: JSON_TYPE }];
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
