import { html } from '../html.mjs';

// ONE component for every refusal surface (house rule #135 — no bespoke error markup per tab):
// scope/abstention wear the amber "honest refusal" tone (spike .conflict/.bubble.refusal);
// anything else (network, unexpected) wears the red .error tone. `message` is always a text
// child — never innerHTML. CSS (not this component) narrows the look inside a chat thread
// via the `.msgs .refusal`/`.msgs .error` descendant rules in styles.css.
export function Refusal({ kind, message }) {
  const cls = kind === 'scope' || kind === 'abstention' ? 'refusal' : 'error';
  return html`<div class=${cls}>${message}</div>`;
}

/** The session ended: the shell takes over, the screen says nothing of its own. */
export function lostAuth(e) {
  return Boolean(e && e.kind === 'auth');
}

/** What a screen keeps of a read that failed, for Refusal to say. */
export function failed(e) {
  return { status: 'error', kind: (e && e.kind) || 'error', message: (e && e.message) || String(e) };
}
