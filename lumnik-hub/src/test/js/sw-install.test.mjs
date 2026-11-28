import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

// The hub serves the shell files `immutable, max-age=86400`. A new worker that fills its cache
// through the HTTP cache stores the old copy under the new CACHE name, and the cache-first fetch
// handler serves it until the next bump: the bump would reach a returning visitor never (#2197).
const SW = 'lumnik-hub/src/main/resources/META-INF/resources/app/sw.js';

/** Runs sw.js against a fake worker scope, fires `install`, and returns what cache.addAll received. */
async function installRequests() {
  const listeners = {};
  let added;
  const scope = {
    location: new URL('https://hub.example/app/sw.js'),
    addEventListener: (type, fn) => { listeners[type] = fn; },
    skipWaiting: async () => {},
    clients: { claim: async () => {} },
  };
  const sandbox = {
    self: scope,
    // a worker resolves a relative URL against its own location; Node's Request has no base
    Request: class extends Request {
      constructor(input, init) { super(typeof input === 'string' ? new URL(input, scope.location) : input, init); }
    },
    URL,
    caches: { open: async () => ({ addAll: async (list) => { added = list; } }) },
  };
  vm.runInNewContext(readFileSync(SW, 'utf8'), sandbox);
  let done;
  listeners.install({ waitUntil: (p) => { done = p; } });
  await done;
  return [...added];   // built in the sandbox's realm: copied, so strict equality compares arrays of this one
}

/** The shell sw.js lists, each entry resolved against the worker's location as the browser does. */
function listedShell() {
  const sw = readFileSync(SW, 'utf8');
  const list = sw.slice(sw.indexOf('const SHELL = ['), sw.indexOf('];'));
  return [...list.matchAll(/'([^']+)'/g)].map((m) => new URL(m[1], 'https://hub.example/app/sw.js').href);
}

test('installing a new worker revalidates every shell file past the HTTP cache', async () => {
  const added = await installRequests();
  assert.deepEqual(added.map((r) => (r instanceof Request ? r.url : String(r))), listedShell(),
    'every listed file, under /app/, nothing dropped');
  const cached = added.filter((r) => !(r instanceof Request) || r.cache !== 'no-cache').map((r) => String(r.url ?? r));
  assert.deepEqual(cached, [], `read from the HTTP cache — an old copy under the new CACHE: ${cached.join(', ')}`);
});
