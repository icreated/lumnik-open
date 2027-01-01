import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  listVitals, probeVitals, vitalCards,
} from '../../main/resources/META-INF/resources/app/src/vitals.mjs';

const NOW = Date.parse('2026-12-25T09:00:00Z');
const rule = (over = {}) => ({
  name: 'retard', title: 'Part en retard', business: 'healthy', reason: 'rule.healthy', trust: 'attested',
  confirmed: true, dataAsOf: '2026-12-25T06:00:00Z', doubts: [], ...over,
});
const card = (over) => vitalCards([rule(over)], NOW)[0];

test('a confirmed rule in the green: two words, the date of its data, nothing else to say', () => {
  const c = card();
  assert.deepEqual(c.business, { text: 'Dans le vert', tone: 'ok' });
  assert.deepEqual(c.trust, { text: 'Données à jour', tone: 'ok' });
  assert.match(c.asOf, /^Données du 25 déc\. à .*\(il y a 3 h\)$/);
  assert.deepEqual(c.doubts, []);
  assert.equal(c.why, null);
  assert.equal(c.owner, null);
});

test('« Dans le vert » is not green on data nobody vouches for', () => {
  for (const trust of ['late', 'unknown', 'unwatched', 'failed']) {
    assert.deepEqual(card({ trust, confirmed: false }).business, { text: 'Dans le vert', tone: 'quiet' }, trust);
  }
});

test('a source nobody watches is grey, a late one amber, a failed one red', () => {
  assert.equal(card({ trust: 'unwatched', confirmed: false }).trust.tone, 'quiet');
  assert.equal(card({ trust: 'late', confirmed: false }).trust.tone, 'warn');
  assert.equal(card({ trust: 'failed', confirmed: false }).trust.tone, 'bad');
});

test('a watch and a critical keep their colour whatever the trust', () => {
  assert.deepEqual(card({ business: 'critical', trust: 'late', confirmed: false }).business, { text: 'Critique', tone: 'bad' });
  assert.deepEqual(card({ business: 'watch', trust: 'late', confirmed: false }).business, { text: 'À surveiller', tone: 'warn' });
});

test('the morning the file did not come: said once, with the hour it was due, in its own zone', () => {
  const missed = { code: 'delivery.missed', since: '2026-12-25T06:00:00Z', zone: 'Europe/Paris' };
  const c = card({ trust: 'late', confirmed: false, doubts: [missed, { ...missed }] });
  assert.equal(c.doubts.length, 1);
  assert.match(c.doubts[0], /^Un fichier attendu n’est pas arrivé \(prévu le 25 déc\. à 07:00\)\.$/);
  assert.equal(card({ doubts: [{ code: 'delivery.missed' }] }).doubts[0], 'Un fichier attendu n’est pas arrivé.');
});

test('a list the hub cut says there is more', () => {
  const failed = { code: 'run.failed', since: '2026-12-25T06:00:00Z' };
  assert.equal(card({ trust: 'failed', confirmed: false, doubts: [failed], omitted: 1 }).doubts.at(-1),
    'D’autres points restent à vérifier.');
  assert.equal(card({ trust: 'failed', confirmed: false, doubts: [failed], omitted: 0 }).doubts.length, 1);
});

test('rows a source accepts are said with their number, and the card stays confirmed', () => {
  const rows = (count) => [{ code: 'content.rows-without-key', count }];
  const c = card({ accepted: rows(3) });
  assert.deepEqual(c.accepted, ['3 lignes sans identifiant, acceptées. Le chiffre est calculé sans elles.']);
  assert.deepEqual(c.business, { text: 'Dans le vert', tone: 'ok' });
  assert.deepEqual(c.trust, { text: 'Données à jour', tone: 'ok' });
  assert.deepEqual(c.doubts, [], 'never among the doubts');
  assert.deepEqual(card({ accepted: rows(1) }).accepted, ['1 ligne sans identifiant, acceptée. Le chiffre est calculé sans elle.']);
  assert.match(card({ accepted: rows(12345) }).accepted[0], /^12\s345 lignes /u);
});

test('an older export put back is said, and the card stays confirmed', () => {
  assert.deepEqual(card({ accepted: [{ code: 'delivery.stepped-back' }] }).accepted,
    ['Un export plus ancien a été remis en place. Le chiffre et sa date sont les siens.']);
});

test('no accepted row is no line; an older hub sends none, a newer one may send a code unknown here', () => {
  assert.deepEqual(card().accepted, []);
  assert.deepEqual(card({ accepted: [] }).accepted, []);
  for (const code of ['new.code', 'toString']) {
    assert.deepEqual(card({ accepted: [{ code, count: 2 }] }).accepted, ['Un écart a été accepté dans une source.']);
  }
});

test('beside a doubt, what is accepted keeps its own line', () => {
  const c = card({ trust: 'failed', confirmed: false, doubts: [{ code: 'run.failed' }],
    accepted: [{ code: 'content.rows-without-key', count: 2 }] });
  assert.equal(c.doubts.length, 1);
  assert.equal(c.accepted.length, 1);
});

test('no answer says why, and an answer never does', () => {
  assert.equal(card({ business: 'unknown', reason: 'result.none', confirmed: false }).why, 'Le chiffre n’est pas encore calculé.');
  assert.equal(card({ business: 'critical', reason: 'result.none' }).why, null);
});

test('the most serious first; an unknown state counts as no answer', () => {
  const names = vitalCards([
    rule({ name: 'a', title: 'A' }),
    rule({ name: 'b', title: 'B', trust: 'late', confirmed: false }),
    rule({ name: 'c', title: 'C', business: 'new-state', confirmed: false }),
    rule({ name: 'd', title: 'D', business: 'watch' }),
    rule({ name: 'e', title: 'E', business: 'critical' }),
  ], NOW).map((c) => c.id);
  assert.deepEqual(names, ['e', 'd', 'c', 'b', 'a']);
});

test('words a newer hub sends are said as something to check, never hidden', () => {
  const c = card({ business: 'new', trust: 'constructor', confirmed: false, doubts: [{ code: 'toString' }] });
  assert.deepEqual(c.business, { text: 'Pas de réponse', tone: 'quiet' });
  assert.deepEqual(c.trust, { text: 'Données à vérifier', tone: 'warn' });
  assert.deepEqual(c.doubts, ['Un point reste à vérifier.']);
});

test('a rule is called by its metric; its own name only when two share that title, or there is none', () => {
  assert.equal(card().name, null);
  const two = vitalCards([rule({ name: 'un' }), rule({ name: 'deux' })], NOW);
  assert.deepEqual(two.map((c) => c.name).sort(), ['deux', 'un']);
  assert.equal(card({ title: null }).title, 'retard');
});

test('no date is said, never a blank; a zone the browser does not know is told in UTC', () => {
  assert.equal(card({ dataAsOf: null }).asOf, 'Données sans date');
  assert.equal(card({ dataAsOf: 'not a date' }).asOf, 'Données sans date');
  assert.equal(card({ doubts: [{ code: 'delivery.missed', since: '2026-12-25T06:00:00Z', zone: 'Mars/Olympus' }] }).doubts[0],
    'Un fichier attendu n’est pas arrivé (prévu le 25 déc. à 06:00 UTC).');
});

test('a date of another year says it, by the clock the card is read at (#2885)', () => {
  assert.match(card({ dataAsOf: '2024-12-29T09:00:00Z' }).asOf, /^Données du 29 déc\. 2024 à /);
  assert.equal(card({ doubts: [{ code: 'run.failed', since: '2025-12-29T09:00:00Z', zone: 'UTC' }] }).doubts[0],
    'La dernière lecture d’une source a échoué le 29 déc. 2025 à 09:00.');
});

test('nothing to read is no card', () => {
  assert.deepEqual(vitalCards(undefined), []);
  assert.deepEqual(vitalCards([]), []);
});

// The hub's codes are read from the hub: one added there without its sentence here fails, instead of being told to a
// person as « un point reste à vérifier ».
test('every reason the hub may give a doubt has its own sentence', () => {
  const java = readFileSync('lumnik-hub/src/main/java/io/lumnik/hub/lux/ReasonCodes.java', 'utf8');
  const codes = [...java.matchAll(/= "([a-z-]+\.[a-z-]+)"/g)].map((m) => m[1]);
  assert.ok(codes.length >= 20, `read ${codes.length} codes`);
  const answers = ['result.none', 'value.unknown', 'policy.invalid'];
  const noDoubt = ['delivery.healthy', 'delivery.stepped-back'];   // the second is told as accepted, above
  const quiet = codes.filter((c) => !c.startsWith('rule.') && !noDoubt.includes(c) && !answers.includes(c)
    && card({ doubts: [{ code: c }] }).doubts[0] === 'Un point reste à vérifier.');
  assert.deepEqual(quiet, []);
  for (const reason of [...answers, 'evaluation.error']) {
    assert.ok(card({ business: 'unknown', reason, confirmed: false }).why, reason);
  }
});

test('both reads keep to the app’s scope; the tab shows when the scope holds a rule', async () => {
  const urls = [];
  const api = (answer) => ({ json: async (url) => { urls.push(url); return answer; } });
  await listVitals(api({ vitals: [] }), 'credit');
  assert.equal(await probeVitals(api([{ name: 'x' }]), 'credit'), true);
  assert.equal(await probeVitals(api([]), 'credit'), false);
  assert.deepEqual(urls, ['/api/lux?scope=credit', '/api/vitals?scope=credit', '/api/vitals?scope=credit']);
});
