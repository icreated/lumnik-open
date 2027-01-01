import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { since, when, cell, dataAsOfLabel, dataAsOfLine, heldByText, doorGesture, ledgerValue, disputedBlock, analyticAsk } from '../../main/resources/META-INF/resources/app/src/format.mjs';
import { setLocale } from '../../main/resources/META-INF/resources/app/src/locale.mjs';

const HERE = process.env.TZ;
afterEach(() => {
  if (HERE === undefined) delete process.env.TZ; else process.env.TZ = HERE;
  setLocale(null);   // its formatters keep the zone they were made in
});

test('since(): 30s → "il y a 1 min" (Math.max(1,...) floors sub-minute to 1)', () => {
  const now = Date.parse('2026-07-12T10:00:30Z');
  assert.equal(since('2026-07-12T10:00:00Z', now), 'il y a 1 min');
});

test('since(): 59 min → minute branch, rounded', () => {
  const now = Date.parse('2026-07-12T10:59:00Z');
  assert.equal(since('2026-07-12T10:00:00Z', now), 'il y a 59 min');
});

test('since(): 2h → hour branch, rounded', () => {
  const now = Date.parse('2026-07-12T12:00:00Z');
  assert.equal(since('2026-07-12T10:00:00Z', now), 'il y a 2 h');
});

test('since(): 3j → day branch, rounded', () => {
  const now = Date.parse('2026-07-15T10:00:00Z');
  assert.equal(since('2026-07-12T10:00:00Z', now), 'il y a 3 j');
});

test('since(): defaults now to Date.now() when omitted', () => {
  const iso = new Date(Date.now() - 5000).toISOString();
  assert.equal(since(iso), 'il y a 1 min');
});

test('cell(): null → em dash', () => {
  assert.equal(cell(null), '—');
});

test('cell(): undefined → em dash', () => {
  assert.equal(cell(undefined), '—');
});

test('cell(): 0 → "0", not the em dash (falsy but present)', () => {
  assert.equal(cell(0), '0');
});

test('cell(): a string value passes through as a String()', () => {
  assert.equal(cell('x'), 'x');
});

test('dataAsOfLabel: names the freshness in business words, absent stays absent', () => {
  const now = Date.parse('2026-08-25T12:00:00Z');
  // P6: the dial the meeting question needed — relative, in the PWA's voice.
  assert.equal(dataAsOfLabel('2026-08-25T09:00:00Z', now), 'données : il y a 3 h');
  assert.equal(dataAsOfLabel('2026-08-23T09:00:00Z', now), 'données : il y a 2 j');
  // no completed run -> no label, never a fabricated one (absence is stated by silence here)
  assert.equal(dataAsOfLabel(null, now), null);
  assert.equal(dataAsOfLabel(undefined, now), null);
  assert.equal(dataAsOfLabel('', now), null);
});

// #2400: the source holding the date, as the hub names it to this caller, follows the label; none named, the label
// stays as it was. The hub sends only text it means as a name: anything else names nothing.
test('dataAsOfLine: names the source holding the date when the hub names it', () => {
  const now = Date.parse('2026-04-27T07:00:00Z');
  const asOf = '2026-02-27T07:00:00Z';
  assert.equal(dataAsOfLine({ dataAsOf: asOf, dataAsOfHeldBy: { connector: 'product_reference', endpoint: 'list' } }, now),
    'données : il y a 59 j (source la plus ancienne : product_reference/list)');
  assert.equal(dataAsOfLine({ dataAsOf: asOf, dataAsOfHeldBy: { connector: 'product_reference' } }, now),
    'données : il y a 59 j (source la plus ancienne : product_reference)');
  assert.equal(dataAsOfLine({ dataAsOf: asOf, dataAsOfHeldBy: { metric: 'overdue' } }, now),
    'données : il y a 59 j (source la plus ancienne : métrique overdue)');
  assert.equal(dataAsOfLine({ dataAsOf: asOf }, now), 'données : il y a 59 j');
  // no date, no line — whatever the source
  assert.equal(dataAsOfLine({ dataAsOf: null, dataAsOfHeldBy: { connector: 'c' } }, now), null);
  assert.equal(dataAsOfLine(null, now), null);
  for (const odd of [null, undefined, '', 'c', [], { connector: '' }, { connector: 3 }, { endpoint: 'e' }]) {
    assert.equal(heldByText(odd), null, JSON.stringify(odd));
  }
  assert.equal(heldByText({ connector: 'c', endpoint: '' }), 'c');
});

test('doorGesture renders only the doors this surface actually has', () => {
  // The wording promises what the button reaches — the fiches — not the detail screen one tap
  // further where the disagreements are actually shown (#515).
  assert.equal(doorGesture('conflicts'), 'Ouvrir les fiches — les désaccords sont sur chaque fiche');
  assert.equal(doorGesture('lifecycle'), null);
  // A token from a newer hub is silence, never text rendered raw.
  assert.equal(doorGesture('a-door-from-a-newer-hub'), null);
  assert.equal(doorGesture(undefined), null);
});

test('ledgerValue(): null/undefined → "(empty)"; the real empty string and values stay', () => {
  assert.equal(ledgerValue(null), '(empty)');
  assert.equal(ledgerValue(undefined), '(empty)');
  assert.equal(ledgerValue(''), '');
  assert.equal(ledgerValue('Pumps'), 'Pumps');
});

test('disputedBlock(): nothing to show for an empty or missing list', () => {
  assert.equal(disputedBlock([], false), null);
  assert.equal(disputedBlock(undefined, false), null);
});

test('disputedBlock(): counted and excluded read in French, sources with (empty) for null', () => {
  const b = disputedBlock([
    { key: 'P-1008', column: 'city', label: 'Ville', matched: 'Lyon', retained: 'Lyon', counted: true,
      sources: [{ src: 't_erp', value: 'Lyon' }, { src: 't_crm', value: 'Villeurbanne' }] },
    { key: 'P-1002', column: 'city', label: 'Ville', matched: 'Milan', retained: 'Milano', counted: false,
      sources: [{ src: 't_erp', value: 'Milano' }, { src: 't_crm', value: null }] },
  ], true);
  assert.equal(b.title, '⚡ Désaccord sur une valeur filtrée');
  assert.deepEqual(b.items, [
    { head: 'P-1008 · Ville — comptée avec « Lyon »', sources: 't_erp : Lyon · t_crm : Villeurbanne' },
    { head: 'P-1002 · Ville — écartée, alors qu\'une source indique « Milan »', sources: 't_erp : Milano · t_crm : (empty)' },
  ]);
  assert.equal(b.more, '… et d\'autres fiches');
});

test('disputedBlock(): no "more" line when nothing was cut; label falls back to the column', () => {
  const b = disputedBlock([{ key: 'K', column: 'city', label: '', matched: 'X', retained: 'X', counted: true, sources: [] }], false);
  assert.equal(b.items[0].head, 'K · city — comptée avec « X »');
  assert.equal(b.more, null);
});

test('analyticAsk(): the French-only PWA names its answer language (#879)', () => {
  assert.deepEqual(analyticAsk('SO-000004 statut ?', 'desk'),
    { question: 'SO-000004 statut ?', mode: 'analytic', scope: 'desk', lang: 'fr' });
});

test('analyticAsk(): a follow-up carries the sentence it continues; a standalone question carries none (#1097)', () => {
  assert.deepEqual(analyticAsk('Et HAWARD ?', 'desk', 'Les références Badu ?'),
    { question: 'Et HAWARD ?', mode: 'analytic', scope: 'desk', lang: 'fr', previous: 'Les références Badu ?' });
  assert.deepEqual(analyticAsk('Combien ?', 'desk', null),
    { question: 'Combien ?', mode: 'analytic', scope: 'desk', lang: 'fr' });
});

// #2885: "29 déc. à 10:00" on a file of 2024 read as this year's
test('when(): the year is said when it is not the current one, in the locale', () => {
  const now = Date.parse('2026-12-29T12:00:00Z');
  assert.equal(when('2026-12-03T06:00:00Z', 'Europe/Paris', now), '3 déc. à 07:00');
  assert.equal(when('2024-12-29T09:00:00Z', 'Europe/Paris', now), '29 déc. 2024 à 10:00');
  assert.equal(when('2027-01-02T09:00:00Z', 'Europe/Paris', now), '2 janv. 2027 à 10:00');
  assert.equal(when('2024-12-29T09:00:00Z', 'Mars/Olympus', now), '29 déc. 2024 à 09:00 UTC');
  for (const none of [null, undefined, '', '   ', 'not a date']) assert.equal(when(none, 'UTC', now), null, String(none));
  setLocale('en-US');
  assert.match(when('2024-12-29T09:00:00Z', 'UTC', now), /^Dec 29, 2024 à 09:00/);
});

test('when(): around New Year, the date\'s year is its zone\'s and the current one the reader\'s', () => {
  process.env.TZ = 'Europe/Paris';
  setLocale(null);
  const justAfter = Date.parse('2026-12-31T23:30:00Z');    // 00:30 on 1 January 2027 for this reader
  assert.equal(when('2026-12-31T23:10:00Z', undefined, justAfter), '1 janv. à 00:10');
  assert.equal(when('2026-12-31T22:50:00Z', undefined, justAfter), '31 déc. 2026 à 23:50');
  assert.equal(when('2026-12-31T23:10:00Z', 'UTC', justAfter), '31 déc. 2026 à 23:10');
  const justBefore = Date.parse('2026-12-31T22:30:00Z');   // 23:30 on 31 December 2026
  assert.equal(when('2026-12-31T22:10:00Z', undefined, justBefore), '31 déc. à 23:10');
  assert.equal(when('2027-01-01T06:00:00Z', undefined, justBefore), '1 janv. 2027 à 07:00');
});
