// Browse scenario: anonymous users list events and open one seat map. No login anywhere.
import http from 'k6/http';
import { check } from 'k6';
import { arrivalRate, handleSummary, load, summaryOptions } from './lib/summary.js';
import { API, findEvents, seatMap } from './lib/api.js';
import { BROWSE_EVENTS, SEATS_PER_BROWSE_EVENT, browseEvent } from './lib/seed.js';

export { handleSummary };

export const options = {
	...summaryOptions,
	scenarios: { browse: arrivalRate() },
};

export function setup() {
	return { eventIds: findEvents(Array.from({ length: BROWSE_EVENTS }, (_, i) => browseEvent(i + 1))).map((e) => e.id) };
}

export default function ({ eventIds }) {
	// Exactly two measured requests per iteration: one list page, one seat map.
	const list = http.get(`${API}/events?page=0&size=12`, load('GET /events'));
	check(list, { 'event list is 200': (r) => r.status === 200 });
	const seats = seatMap(eventIds[(__VU + __ITER) % eventIds.length], null, load('GET /events/{id}/seats'));
	check(seats, {
		'seat map is complete': (r) => r.status === 200
			&& r.json().reduce((n, zone) => n + zone.seats.length, 0) === SEATS_PER_BROWSE_EVENT,
	});
}
