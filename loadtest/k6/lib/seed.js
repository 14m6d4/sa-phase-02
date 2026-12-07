// What seed.sql (baseline) and seed_v2.py (phase 2) create; keep the three in step.
export const BOOK_EVENTS = 400;
export const SEATS_PER_BOOK_EVENT = 1000;
export const BROWSE_EVENTS = 20;
export const SEATS_PER_BROWSE_EVENT = 1000;
export const CONTENTION_EVENTS = 20;
export const HOT_SALE_EVENTS = 4;
export const HOT_SALE_SEATS = 5000;

const pad = (n, width) => String(n).padStart(width, '0');
export const browseEvent = (n) => `Loadtest Browse ${pad(n, 2)}`;
export const bookEvent = (n) => `Loadtest Book ${pad(n, 4)}`;
export const contentionEvent = (n) => `Loadtest Contention ${pad(n, 2)}`;
export const hotSaleEvent = (n) => `Loadtest Hot Sale ${n}`;
