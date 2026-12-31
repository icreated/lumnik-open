// A page left open (#2865): its ages are drawn again each minute, its data read again each five, and both at once when the
// page comes back to the front. The one clock of the app: an age drawn once still said « il y a 1 min » the next day.

export const MINUTE_MS = 60 * 1000;
export const REFRESH_MS = 5 * MINUTE_MS;

/** Calls `act` every `period` while the page is shown and once each time it comes back; returns what stops it. */
export function whileShown(period, act, doc = document) {
  const tick = () => { if (!doc.hidden) act(); };
  const timer = setInterval(tick, period);
  doc.addEventListener('visibilitychange', tick);
  return () => { clearInterval(timer); doc.removeEventListener('visibilitychange', tick); };
}
