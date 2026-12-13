// Lux under load (#2336): GET /api/platform/lux, every vital of the tenant at once, the read a monitoring tool polls.
// Seed the hub first with ../lux-seed.sh (50 vitals over 200 csv-file endpoints): the budget is 50 rules over 200
// endpoints in under a second.
//
// Env knobs:
//   MAX_VUS      virtual users reading at once  (default 5)
//   DURATION     how long they read             (default 60s)
//   P95_MS       p95 gate, ms                   (default 1000)
//   THINK_MS     think time between requests    (default 200)
import http from 'k6/http';
import { check, sleep } from 'k6';
import { BASE, authParams, numEnv } from './lib.js';

const VUS = numEnv('MAX_VUS', 5);
const P95 = numEnv('P95_MS', 1000);

export const options = {
  scenarios: {
    lux: { executor: 'constant-vus', vus: VUS, duration: __ENV.DURATION || '60s' },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{endpoint:lux}': [`p(95)<${P95}`],
  },
};

// One read before the load, untimed: the size the budget is measured at, in the output.
export function setup() {
  const res = http.get(`${BASE}/api/platform/lux`, authParams('setup'));
  if (res.status !== 200) {
    throw new Error(`GET /api/platform/lux answered ${res.status} — is the hub seeded, and the caller an integrator?`);
  }
  const answer = res.json();
  let reasons = 0;
  for (const r of answer.rules) reasons += r.trust.reasons.length;
  console.log(`lux: ${answer.rules.length} rules, ${reasons} trust reasons shown, ${res.body.length} bytes`);
}

export default function () {
  const res = http.get(`${BASE}/api/platform/lux`, authParams('lux'));
  check(res, {
    'status 200': (r) => r.status === 200,
    'lux 1': (r) => r.status === 200 && r.json('lux') === '1',
  });
  sleep(numEnv('THINK_MS', 200) / 1000);
}
