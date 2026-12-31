import { test, mock, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { whileShown, MINUTE_MS, REFRESH_MS } from '../../main/resources/META-INF/resources/app/src/refresh.mjs';

afterEach(() => mock.timers.reset());

/** A page that hides and comes back when the test says so. */
function page() {
  const heard = new Set();
  return {
    hidden: false,
    addEventListener: (_, f) => heard.add(f),
    removeEventListener: (_, f) => heard.delete(f),
    turn(hidden) { this.hidden = hidden; for (const f of [...heard]) f(); },
    heard,
  };
}

// #2865: an app left open for 26 hours still said « il y a 1 min »
test('acts at each period while the page is shown, at once when it comes back, never while it is hidden', () => {
  mock.timers.enable({ apis: ['setInterval'] });
  const doc = page();
  let acts = 0;
  const stop = whileShown(MINUTE_MS, () => { acts += 1; }, doc);
  assert.equal(acts, 0, 'the caller did its first act itself');
  mock.timers.tick(2 * MINUTE_MS);
  assert.equal(acts, 2);
  doc.turn(true);
  mock.timers.tick(5 * MINUTE_MS);
  assert.equal(acts, 2, 'hidden: nobody reads it');
  doc.turn(false);
  assert.equal(acts, 3, 'back: at once, not at the next period');
  stop();
  mock.timers.tick(5 * MINUTE_MS);
  doc.turn(false);
  assert.equal(acts, 3);
  assert.equal(doc.heard.size, 0);
});

test('the ages are drawn each minute, the hub is read each five', () => {
  assert.equal(MINUTE_MS, 60_000);
  assert.equal(REFRESH_MS, 300_000);
});
