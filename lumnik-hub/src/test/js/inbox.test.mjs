import { test, afterEach, mock } from 'node:test';
import assert from 'node:assert/strict';
import { createDesk, listInbox, listOpen, treat, refuseTreat, openCount, decisionSections, getDecision, settle, groupOrder, explainDecision, explanationOf, offersExplanation, settleExplanation }
  from '../../main/resources/META-INF/resources/app/src/inbox.mjs';
import { setLocale } from '../../main/resources/META-INF/resources/app/src/locale.mjs';

afterEach(() => setLocale(null));

// The decisions below are of 2026: a date says its year once that year is over (#2885), so the clock stands still here.
mock.timers.enable({ apis: ['Date'], now: Date.parse('2026-12-15T12:00:00Z') });

const NNBSP = '\u202f'; // fr-FR's thousands separator, as metrics.test.mjs declares it

// The door's answers (GET /api/inbox/{id}, #2222), as lm's output/decision_test.go writes them.
const productOver4500 = {
  id: 16, occurredAt: '2026-11-28T23:26:09.034713Z', type: 'decision.product-over-4500', process: 'product-over-4500',
  message: 'P-1003 dépasse 4 500 € commandés — 5090 €', entity: 'connector.metric_product_value',
  entityKey: '{"code":"P-1003"}', acked: false,
  evidence: {
    scope: 'desk',
    margin: { value: 5090.00, column: 'order_value', operator: '>', threshold: 4500, distance_inside: 590.00 },
    metric: { name: 'product_value', as_of: '2026-11-28T23:26:02.773354Z', title: 'Valeur commandée par produit (suivie)',
      generation: 4, computed_at: '2026-11-28T23:26:04.047706Z', definition_version: 1 },
    values: [{ unit: 'EUR', value: 5090.00, column: 'order_value', definition: 'sum(amount), by code' }],
    subject: { code: 'P-1003' }, disputed: 0, condition: ['order_value > 4500'],
    entered_since: { last_outside_generation: 2 },
  },
  reading: { match: 'all', endsWhen: 'any', conditions: [{ column: 'order_value', operator: '>', value: 5090.00,
    unit: 'EUR', definition: 'sum(amount), by code', operand: { kind: 'numeric', value: '4500' }, endOperator: '<=' }] },
};

const withReading = (subject, ...conditions) => ({
  id: 7, occurredAt: '2026-11-29T07:00:40Z', process: 'p', message: 'm', entityKey: 'k', acked: true,
  evidence: { subject }, reading: { match: 'all', endsWhen: 'any', conditions },
});

const cond = (column, operator, value, operand, endOperator, unit = null, definition = null) =>
  ({ column, operator, value, unit, definition, operand, endOperator });

const sections = (d) => Object.fromEntries(decisionSections(d).map((x) => [x.label, x.lines]));

test('a number with its margin, in French', () => {
  const s = sections(productOver4500);
  assert.deepEqual(s['Pourquoi'], [`order_value > 4${NNBSP}500 : 5${NNBSP}090,00 EUR, 590,00 au-dessus du seuil`, 'sum(amount), by code']);
  assert.deepEqual(s['Prendrait fin'], [`si order_value ≤ 4${NNBSP}500`]);
  assert.deepEqual(s['Depuis'], ['condition non remplie au résultat 2']);
  assert.deepEqual(s['Contesté'], ['non']);
  assert.equal(s['Résultat'][0], 'Valeur commandée par produit (suivie) · n° 4');
  assert.match(s['Résultat'][1], /^données du \d{1,2} nov\. à \d{2}:\d{2}$/); // the result's date, as lm prints it
  assert.deepEqual(s['Groupe'], ['code P-1003']);
});

// #2865: the value a condition holds for never reads as its limit, nor as zero
test('the value read keeps every digit that proves the condition', () => {
  const why = (...c) => sections(withReading({}, cond(...c)))['Pourquoi'][0];
  const limit = (value) => ({ kind: 'numeric', value });
  assert.equal(why('ratio', '>', 0.05004, limit('0.05'), '<='), 'ratio > 0,05 : 0,05004');
  assert.equal(why('conc', '>', 0.00025, limit('0.0001'), '<=', 'mg/L'), 'conc > 0,0001 : 0,00025 mg/L');
  assert.equal(why('ph', '<', 6.99996, limit('7'), '>='), 'ph < 7 : 6,99996');
  assert.equal(why('share', '>', 25.004, limit('25'), '<=', '%'), 'share > 25 : 25,004 %');
  assert.equal(why('share', '>', 25.016, limit('25'), '<=', '%'), 'share > 25 : 25,02 %', 'the cut still proves it');
  assert.equal(why('x', '>', 1.23456, { kind: 'column', column: 'y' }, '<='), 'x > y : 1,2346');
});

// #2400: the source holding the result's date, as the door names it beside the evidence, follows the date; none named,
// the line is as before. A joined metric's head is never given the decision's source: it is the head result's.
test('the source holding the result\'s date follows it', () => {
  const held = (dataAsOfHeldBy) => sections({ ...productOver4500, dataAsOfHeldBy })['Résultat'][1];
  assert.match(held({ connector: 'product_reference', endpoint: 'list' }),
    /^données du \d{1,2} nov\. à \d{2}:\d{2} \(source la plus ancienne : product_reference\/list\)$/);
  assert.match(held({ metric: 'overdue' }), /\(source la plus ancienne : métrique overdue\)$/);
  assert.match(held(undefined), /^données du \d{1,2} nov\. à \d{2}:\d{2}$/);
  assert.match(held({ connector: 5 }), /^données du \d{1,2} nov\. à \d{2}:\d{2}$/);
});

// #2330: a value counting its open lines to the sources' coverage, its result says that coverage, as lm does
test('the coverage a duration is counted to, after the result date', () => {
  const at = (coverage) => sections({ ...productOver4500, evidence: { ...productOver4500.evidence,
    metric: { ...productOver4500.evidence.metric, coverage_as_of: coverage } } })['Résultat'];
  const lines = at('2026-11-27T22:30:00Z');
  assert.equal(lines.length, 3);
  assert.match(lines[1], /^données du /);
  assert.match(lines[2], /^couverture du \d{1,2} nov\. à \d{2}:\d{2}$/);
  for (const absent of [undefined, null, '', 'x\nforged', 4]) assert.equal(at(absent).length, 2, String(absent));
  assert.equal(sections(productOver4500)['Résultat'].length, 2, 'no coverage, no line');
});

test('the sections come in the order of the spec', () => {
  assert.deepEqual(decisionSections(productOver4500).map((x) => x.label),
    ['Pourquoi', 'Résultat', 'Groupe', 'Depuis', 'Prendrait fin', 'Contesté']);
});

test('a class', () => {
  const s = sections(withReading({ site: 'Nantes' },
    cond('nc_quartile', '=', 'Q4', { kind: 'text', value: 'Q4' }, 'not_equal', null, 'quantile de lots_nc, dans site')));
  assert.deepEqual(s['Pourquoi'], ['nc_quartile = Q4 : Q4', 'quantile de lots_nc, dans site']);
  assert.deepEqual(s['Prendrait fin'], ["si nc_quartile n'est plus Q4"]);
});

test('a contains', () => {
  const s = sections(withReading({}, cond('ref', '~', 'A-1000-B', { kind: 'text', value: '1000' }, 'not_contains')));
  assert.deepEqual(s['Pourquoi'], ['ref contient 1000 : A-1000-B']);
  assert.deepEqual(s['Prendrait fin'], ['si ref ne contient plus 1000']);
});

test('a column operand', () => {
  const s = sections(withReading({}, cond('order_value', '>', 5090, { kind: 'column', column: 'credit_limit', value: 5000,
    unit: 'EUR', definition: null }, '<=', 'EUR')));
  assert.deepEqual(s['Pourquoi'], [`order_value > credit_limit : 5${NNBSP}090,00 EUR`]);
  assert.deepEqual(s['Prendrait fin'], ['si order_value ≤ credit_limit']);
});

// #2305: what the message and emit.fields show is cited too; « Pourquoi » gives each its value and its definition after
// the conditions: a field the message does not name is seen nowhere else. One with no definition shows its value.
test('what the message shows, by its definition', () => {
  const d = withReading({ client: 'C-1' },
    cond('recent_mean', '<=', 0, { kind: 'numeric', value: '0' }, '>', null, 'series of commandes'));
  d.reading.cited = [
    { column: 'derniere_commande', value: '2026-10-09', unit: null, definition: 'max(date_commande), by client' },
    { column: 'commandes', value: 23, unit: null, definition: 'count(rows), by client' },
    { column: 'daily_sales', value: 5, unit: 'u', definition: 'avg(daily_out), by client' },
    { column: 'sans_definition', value: 1, unit: null, definition: null },
    { column: 'blanche', value: 2, unit: null, definition: '   ' },
  ];
  assert.deepEqual(sections(d)['Pourquoi'], ['recent_mean ≤ 0 : 0', 'series of commandes',
    'derniere_commande : 2026-10-09', 'max(date_commande), by client', 'commandes : 23', 'count(rows), by client',
    'daily_sales : 5 u', 'avg(daily_out), by client', 'sans_definition : 1', 'blanche : 2']);
});

// #2362: the lab replay's decision (class-a-part-falls-below-cover, R39006000), as the door answers it. Each formula's
// definition unfolds every formula it reads; the hub hands its parts beside it, in its order.
const PARETO = "pareto(valeur, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and ≤ 0 "
  + "unclassified: this group's class; null when unclassified";
const ROWS = 'over: by fournisseur, article, libelle';
const JOURS = ['formula(greatest(15 - couverture, 0))', 'couverture = formula(round(stock / conso, 1))',
  'stock = sum(stock)', 'conso = sum(conso_jour)', ROWS];
const COUVERTURE = ['formula(round(stock / conso, 1))', 'stock = sum(stock)', 'conso = sum(conso_jour)', ROWS];
const MANQUE = ['formula(round(jours_sous_seuil * conso, 0))', 'jours_sous_seuil = formula(greatest(15 - couverture, 0))',
  'conso = sum(conso_jour)', 'couverture = formula(round(stock / conso, 1))', 'stock = sum(stock)', ROWS];

const replay = (parted) => {
  const value = (v, parts) => ({ ...v, definition: parts.join('; '), ...(parted ? { parts } : {}) });
  const d = withReading({ fournisseur: 'FOURN-A', article: 'R39006000', libelle: 'Joint de corps de pompe Ultraflow / 5P2R' },
    cond('classe', '=', 'A', { kind: 'text', value: 'A' }, 'not_equal', null, PARETO),
    value(cond('jours_sous_seuil', '>', 6.0, { kind: 'numeric', value: '0' }, '<=', 'j'), JOURS));
  d.reading.cited = [value({ column: 'couverture', value: 9.0, unit: 'j' }, COUVERTURE),
    value({ column: 'manque_unites', value: 72, unit: 'u' }, MANQUE)];
  return d;
};

test('each part of a definition is shown once, by the first value that reads it', () => {
  assert.deepEqual(sections(replay(true))['Pourquoi'], [
    'classe = A : A', PARETO,
    'jours_sous_seuil > 0 : 6 j', JOURS.join('; '),
    // its formula and all it reads are said above: its figure alone
    'couverture : 9 j',
    // its own formula is new; what it reads is said above
    'manque_unites : 72 u', 'formula(round(jours_sous_seuil * conso, 0))',
  ]);
});

// a decision stored before #2362 has no parts: each definition whole, as before
test('a decision without parts shows each definition whole', () => {
  assert.deepEqual(sections(replay(false))['Pourquoi'], [
    'classe = A : A', PARETO,
    'jours_sous_seuil > 0 : 6 j', JOURS.join('; '),
    'couverture : 9 j', COUVERTURE.join('; '),
    'manque_unites : 72 u', MANQUE.join('; '),
  ]);
});

// a part is the hub's, whole: a literal holding "; " is never cut, and parts that are no list of texts are none
test('a part is compared whole; malformed parts fall back to the definition', () => {
  const late = "late = count(rows) filter (libelle='x; y')";
  const d = withReading({}, cond('rate', '>', 2, { kind: 'numeric', value: '1' }, '<=', '%',
    `formula(late / n); ${late}; n = count(rows)`));
  d.reading.conditions[0].parts = ['formula(late / n)', late, 'n = count(rows)'];
  d.reading.cited = [
    { column: 'double', value: 4, unit: null, definition: `formula(late * 2); ${late}`, parts: ['formula(late * 2)', late] },
    { column: 'late', value: 3, unit: null, definition: "count(rows) filter (libelle='x; y')", parts: 'nope' },
    { column: 'n', value: 9, unit: null, definition: 'count(rows)', parts: ['count(rows)', ''] },
  ];
  assert.deepEqual(sections(d)['Pourquoi'], ['rate > 1 : 2 %', `formula(late / n); ${late}; n = count(rows)`,
    'double : 4', 'formula(late * 2)', 'late : 3', "count(rows) filter (libelle='x; y')", 'n : 9', 'count(rows)']);
});

test('several conditions', () => {
  const s = sections(withReading({},
    cond('a', '>', 2, { kind: 'numeric', value: '1' }, '<='),
    cond('b', '<', 1, { kind: 'numeric', value: '2' }, '>=')));
  assert.deepEqual(s['Pourquoi'], ['a > 1 : 2', 'b < 2 : 1']);
  assert.deepEqual(s['Prendrait fin'], ['si a ≤ 1 ou b ≥ 2']);
});

test("the group in the evidence's order, its values never formatted as numbers", () => {
  const s = sections(withReading({ site: 'Nantes', instrument: 'NTE-MS-01', mise_en_service: 2017 },
    cond('x', '>', 2, { kind: 'numeric', value: '1' }, '<=')));
  assert.deepEqual(s['Groupe'], ['site Nantes · instrument NTE-MS-01 · mise_en_service 2017']);
});

test('a text operand is never formatted', () => {
  const s = sections(withReading({},
    cond('code', '=', '0042', { kind: 'text', value: '0042' }, 'not_equal'),
    cond('ref', '~', 'x1000', { kind: 'text', value: '1000' }, 'not_contains')));
  assert.deepEqual(s['Pourquoi'], ['code = 0042 : 0042', 'ref contient 1000 : x1000']);
  assert.deepEqual(s['Prendrait fin'], ["si code n'est plus 0042 ou ref ne contient plus 1000"]);
});

test('a threshold past what a JS number holds is shown as written', () => {
  const s = sections(withReading({}, cond('x', '>', 1, { kind: 'numeric', value: '12345678901234567890.123' }, '<=')));
  assert.deepEqual(s['Pourquoi'], ['x > 12345678901234567890.123 : 1']);
  assert.deepEqual(s['Prendrait fin'], ['si x ≤ 12345678901234567890.123']);
});

test('a late answer never reopens a closed sheet, nor replaces another opening', () => {
  const ready = { id: 16, token: 1, status: 'ready', payload: {} };
  assert.equal(settle(null, 1, ready), null);                                       // closed, or the app left, meanwhile
  const other = { id: 17, token: 2, status: 'loading' };
  assert.equal(settle(other, 1, ready), other);                                     // another card tapped meanwhile
  assert.equal(settle({ id: 16, token: 1, status: 'loading' }, 1, ready), ready);   // still the opening waited for
});

// A → another app → back to A, the same decision opened again before the first answer: the first visit's answer is
// for an opening that is gone, even though its decision id is the one on screen.
test('the same decision opened again: only the latest opening is answered', () => {
  const again = { id: 16, token: 2, status: 'loading' };
  const firstVisit = { id: 16, token: 1, status: 'ready', payload: { message: 'from the first visit' } };
  assert.equal(settle(again, 1, firstVisit), again);
  const secondVisit = { id: 16, token: 2, status: 'ready', payload: { message: 'from this visit' } };
  assert.equal(settle(again, 2, secondVisit), secondVisit);
});

test('without reading: no why, no end', () => {
  const labels = decisionSections({ id: 3, process: 'litige-ouvert', message: 'Commande SO-000013 en litige',
    entityKey: '96357a4a', acked: false }).map((x) => x.label);
  assert.ok(!labels.includes('Pourquoi'));
  assert.ok(!labels.includes('Prendrait fin'));
});

test('malformed sections are skipped, the others shown', () => {
  const d = withReading([1], cond('x', '>', 2, { kind: 'numeric', value: '1' }, '<='));
  d.evidence = { metric: 'x', subject: [1], entered_since: {}, disputed: 'x', margin: 7 };
  const s = sections(d);
  assert.deepEqual(s['Pourquoi'], ['x > 1 : 2']);
  for (const absent of ['Résultat', 'Groupe', 'Depuis', 'Contesté']) assert.ok(!(absent in s), absent);
});

test("the detail is asked within the app's scope", async () => {
  let asked;
  await getDecision({ json: async (url, opts) => { asked = [url, opts]; return {}; } }, 16, 'veille-a');
  assert.deepEqual(asked, ['/api/inbox/16?scope=veille-a', { method: 'GET' }]);
});

// #2225: the group in the metric's by order — by's keys the subject holds, once each, then the subject's others in
// the order received; no by, or a malformed one, keeps the order received.
test('groupOrder: the by order, its gaps and its malformed forms', () => {
  const received = ['article', 'libelle', 'entrepot']; // jsonb's order: keys sorted by length
  assert.deepEqual(groupOrder(received, ['entrepot', 'article', 'libelle']), ['entrepot', 'article', 'libelle']);
  assert.deepEqual(groupOrder(received, undefined), received);
  assert.deepEqual(groupOrder(received, ['entrepot', 'zone', 'article']), ['entrepot', 'article', 'libelle']);
  assert.deepEqual(groupOrder(received, ['entrepot', 'entrepot']), ['entrepot', 'article', 'libelle']);
  assert.deepEqual(groupOrder(received, 'x'), received);
  assert.deepEqual(groupOrder(received, [1, 'article']), received);
  assert.deepEqual(groupOrder(received, [null, 'entrepot']), received);
  assert.deepEqual(groupOrder(received, null), received);
});

test('the group of a decision reads in by order', () => {
  const d = { id: 9, process: 'p', message: 'm', entityKey: 'k', evidence: {
    metric: { name: 'n', by: ['entrepot', 'article', 'libelle'], generation: 9 },
    subject: { article: 'A-1002', libelle: 'Roulement 6204', entrepot: 'Lyon' } } };
  assert.deepEqual(sections(d)['Groupe'], ['entrepot Lyon · article A-1002 · libelle Roulement 6204']);
});

test('a metric section that is not an object leaves the group whole, in the order received', () => {
  const d = { id: 9, process: 'p', message: 'm', entityKey: 'k',
    evidence: { metric: 'x', subject: { article: 'A-1002', entrepot: 'Lyon' } } };
  assert.deepEqual(sections(d)['Groupe'], ['article A-1002 · entrepot Lyon']);
});

// #2223: the model's explanation, asked from the sheet, French, within the app's scope.
test("the explanation is asked in French, within the app's scope, by a POST", async () => {
  let asked;
  await explainDecision({ json: async (url, opts) => { asked = [url, opts]; return {}; } }, 16, 'veille-a');
  assert.deepEqual(asked, ['/api/inbox/16/explanation?scope=veille-a&lang=fr', { json: {} }]);
});

test("the door's answers become the sheet's states", () => {
  assert.deepEqual(explanationOf({ text: 'P-1003 dépasse le seuil de 4500.', lang: 'fr' }),
    { status: 'explained', text: 'P-1003 dépasse le seuil de 4500.' });
  assert.deepEqual(explanationOf({ refused: 'figure' }), { status: 'refused' });
  assert.deepEqual(explanationOf({}), { status: 'unavailable' });
  assert.deepEqual(explanationOf(null), { status: 'unavailable' });
  assert.deepEqual(explanationOf({ text: '' }), { status: 'unavailable' });
});

// #2327: the hub's `explainable` is the one rule — an entry's condition, a descent's band; the app guesses nothing
// from the evidence, and a hub older than the flag, which sends none, offers nothing.
test('the action is offered only with a model there and a decision the hub says is explainable', () => {
  const explainable = { ...productOver4500, explainable: true };
  assert.equal(offersExplanation(explainable, true), true);
  for (const explains of [false, undefined, 'true', 1]) assert.equal(offersExplanation(explainable, explains), false);
  for (const flag of [false, undefined, null, 'true', 1, 'yes']) {
    assert.equal(offersExplanation({ ...productOver4500, explainable: flag }, true), false, String(flag));
  }
  assert.equal(offersExplanation(productOver4500, true), false, 'an old hub: no flag, not explainable');
  assert.equal(offersExplanation(null, true), false);
  assert.equal(offersExplanation(undefined, true), false);
});

test("the flag decides, whatever the evidence says: a descent has no condition and is offered", () => {
  const { condition, ...descent } = productOver4500.evidence;
  assert.equal(offersExplanation({ ...productOver4500, evidence: descent, explainable: true }, true), true);
  assert.equal(offersExplanation({ ...productOver4500, evidence: undefined, explainable: true }, true), true);
  assert.equal(offersExplanation({ ...productOver4500, explainable: false }, true), false, 'a condition the hub cannot read');
});

test('an explanation lands only in the opening that asked', () => {
  const explained = { status: 'explained', text: 't' };
  assert.equal(settleExplanation(null, 1, explained), null);                         // the sheet closed meanwhile
  const other = { id: 17, token: 2, status: 'ready', payload: {} };
  assert.equal(settleExplanation(other, 1, explained), other);                        // another card opened meanwhile
  const asking = { id: 16, token: 1, status: 'ready', payload: {}, explanation: { status: 'pending' } };
  assert.deepEqual(settleExplanation(asking, 1, explained), { ...asking, explanation: explained });
});

// A → another app → back to A, the same decision opened again while the first opening's explanation is on its way.
test("the same decision opened again: the first opening's explanation is dropped", () => {
  const again = { id: 16, token: 2, status: 'ready', payload: {} };
  assert.equal(settleExplanation(again, 1, { status: 'explained', text: 'from the first visit' }), again);
});

// #2274: a missed delivery, as GET /api/inbox/{id} answers it — the evidence ExpectedDeliverySweep writes.
const missedDelivery = {
  id: 41, occurredAt: '2026-12-03T06:15:00Z', type: 'decision.freshness.erp', process: 'connector:erp',
  message: 'the file expected by 07:00 (Europe/Paris) on 2026-12-03 did not come; last file: 2026-12-02 06:58',
  entity: 'erp', entityKey: 'default', acked: false,
  evidence: {
    expects: { every: 'day', by: '07:00', zone: 'Europe/Paris', on: ['mon', 'tue', 'wed', 'thu', 'fri'] },
    occurrence: '2026-12-03T06:00:00Z',
    window: ['2026-12-02T06:00:00Z', '2026-12-03T06:00:00Z'],
    last_file: '2026-12-02T05:58:00Z',
    proof: { run: '0b6f', started: '2026-12-03T06:10:00Z', ended: '2026-12-03T06:11:00Z', files_unchanged: 1 },
  },
};

test('a missed delivery reads in four sections, in the expectation zone', () => {
  assert.deepEqual(sections(missedDelivery), {
    'Attendu': ['avant 07:00 (Europe/Paris) — lun, mar, mer, jeu, ven'],
    'Échéance': ['3 déc. à 07:00'],
    'Dernier fichier': ['2 déc. à 06:58'],
    'Constaté par': ['le passage du 3 déc. à 07:10 · fichiers inchangés : 1'],
  });
});

// #2524: in the tenant's locale, the figures and the days; the words stay the app's, and a decision is never converted
test('en-US: a decision\'s figures and days as the tenant reads them', () => {
  setLocale('en-US');
  const s = sections(productOver4500);
  assert.deepEqual(s['Pourquoi'], ['order_value > 4,500 : 5,090.00 EUR, 590.00 au-dessus du seuil', 'sum(amount), by code']);
  assert.deepEqual(s['Prendrait fin'], ['si order_value ≤ 4,500']);
  const d = sections(missedDelivery);
  assert.deepEqual(d['Échéance'], ['Dec 3 à 07:00 AM']);
  assert.deepEqual(d['Dernier fichier'], ['Dec 2 à 06:58 AM']);
});

test('a missed delivery with no file read yet says so, and every day reads as such', () => {
  const ev = { ...missedDelivery.evidence, last_file: null,
    expects: { every: 'day', by: '07:00', zone: 'UTC', on: ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'] } };
  const s = sections({ ...missedDelivery, evidence: ev });
  assert.deepEqual(s['Dernier fichier'], ['aucun lu']);
  assert.deepEqual(s['Attendu'], ['avant 07:00 (UTC) — tous les jours']);
});

test('a metric decision grows no delivery section', () => {
  const labels = decisionSections(productOver4500).map((x) => x.label);
  for (const l of ['Attendu', 'Échéance', 'Dernier fichier', 'Constaté par']) assert.ok(!labels.includes(l), l);
});

test('an unreadable date of a missed delivery drops its section, the others stay', () => {
  const s = sections({ ...missedDelivery, evidence: { ...missedDelivery.evidence, last_file: 'not a date' } });
  assert.ok(!('Dernier fichier' in s));
  assert.deepEqual(s['Échéance'], ['3 déc. à 07:00']);
});

test('a zone the browser does not know still shows its dates, in UTC and said so', () => {
  const ev = { ...missedDelivery.evidence, expects: { ...missedDelivery.evidence.expects, zone: 'UTC+02:00' } };
  const s = sections({ ...missedDelivery, evidence: ev });
  assert.deepEqual(s['Échéance'], ['3 déc. à 06:00 UTC']);
  assert.deepEqual(s['Dernier fichier'], ['2 déc. à 05:58 UTC']);
});

test('a missed delivery of an earlier hub names its last file under last_delivered; with neither key, no line', () => {
  const { last_file, ...rest } = missedDelivery.evidence;
  assert.deepEqual(sections({ ...missedDelivery, evidence: { ...rest, last_delivered: last_file } })['Dernier fichier'],
    ['2 déc. à 06:58']);
  assert.ok(!('Dernier fichier' in sections({ ...missedDelivery, evidence: rest })));
});

// #2283: a Workflow's due decision, as GET /api/inbox/{id} answers it — the evidence WorkflowDueSweep writes.
const overdueDocument = {
  id: 36473, occurredAt: '2026-12-03T19:44:00Z', type: 'decision.overdue.comptabilisation',
  process: 'workflow:comptabilisation', message: 'FAC-0403 (Garage Lefèvre, 1290 €) : jamais observée en comptabilité',
  entity: 'connector.v_facture', entityKey: 'FAC-0403', acked: false,
  evidence: {
    state: 'PLATEFORME', state_label: 'vue sur la plateforme seulement', due: '2026-11-20',
    due_at: '2026-11-20T23:00:00Z', zone: 'Europe/Paris',
    fields: { montant: '1290.00', client: 'Garage Lefèvre', compte: null },
  },
};

test("a Workflow's overdue decision reads its state, its deadline in the declared zone and its fields", () => {
  assert.deepEqual(sections(overdueDocument), {
    'État': ['PLATEFORME — vue sur la plateforme seulement'],
    'Échéance': ['20 nov. 2026 · passée le 21 nov. à 00:00'],
    'Champs': ['client : Garage Lefèvre', 'compte : —', 'montant : 1290.00'],
  });
});

test("a Workflow's dormancy decision reads since when, the first sighting and the threshold", () => {
  const s = sections({ ...overdueDocument, evidence: {
    state: 'EN LITIGE', since: '2026-10-19T00:06:00Z', first_observed_at: '2026-10-18T23:51:00Z', threshold: '1m' } });
  assert.deepEqual(s['État'], ['EN LITIGE']);
  // in UTC and said so, as the message and lm read it: the browser's zone could move it to another day
  assert.equal(s['Immobile depuis'][0], '19 oct. à 00:06 UTC');
  assert.equal(s['Immobile depuis'][1], 'première observation le 18 oct. à 23:51 UTC');
  assert.equal(s['Immobile depuis'][2], 'seuil 1m');
  assert.ok(!('Échéance' in s) && !('Champs' in s));
});

test("a Workflow's evidence of an unexpected shape drops its section, the others stay; no state, no section", () => {
  const s = sections({ ...overdueDocument, evidence: { ...overdueDocument.evidence, due_at: 'not a date', fields: [1] } });
  assert.deepEqual(s['Échéance'], ['20 nov. 2026']);
  assert.ok(!('Champs' in s));
  assert.deepEqual(sections({ ...overdueDocument, evidence: { ...overdueDocument.evidence, state: '' } }), {});
});

test('a metric decision or a missed delivery grows no Workflow section', () => {
  for (const d of [productOver4500, missedDelivery]) {
    const labels = decisionSections(d).map((x) => x.label);
    for (const l of ['État', 'Immobile depuis', 'Champs']) assert.ok(!labels.includes(l), l);
  }
});

test("a timestamp's deadline reads once, its instant in the declared zone, never the browser's", () => {
  const s = sections({ ...overdueDocument, evidence: { ...overdueDocument.evidence,
    due: '2026-11-20T10:00', due_at: '2026-11-20T09:00:00Z' } });
  assert.deepEqual(s['Échéance'], ['20 nov. à 10:00']);
});

// #2284: the verdict on the sources feeding the decision's table, as frozen when it was decided.
test("a Workflow decision says its sources' verdict, a missed one in its expectation's zone", () => {
  const withHealth = (h) => sections({ ...overdueDocument, evidence: { ...overdueDocument.evidence, source_health: h } });
  assert.deepEqual(withHealth({ status: 'unhealthy', sources: [
    { connector: 'compta', endpoint: 'default', state: 'MISSED', since: '2026-12-03T06:00:00Z', zone: 'Europe/Paris' },
    { connector: 'pa', endpoint: 'default', state: 'SUSPENDED', reason: 'the connector is disabled' },
  ] })['Sources'], ['compta / default : export non livré depuis le 3 déc. à 07:00',
    'pa / default : en pause (the connector is disabled)']);
  assert.deepEqual(withHealth({ status: 'unhealthy', sources: [
    { connector: 'compta', endpoint: 'default', state: 'UNCHECKED', since: '2026-12-03T06:00:00Z', zone: 'Europe/Paris' },
  ] })['Sources'], ['compta / default : échéance du 3 déc. à 07:00 pas encore jugée par un passage terminé']);
  assert.deepEqual(withHealth({ status: 'healthy' })['Sources'], ['livrées comme attendu']);
  assert.deepEqual(withHealth({ status: 'undeclared' })['Sources'], ['aucune livraison déclarée']);
  assert.deepEqual(withHealth({ status: 'unavailable' })['Sources'], ['état des sources indisponible']);
  assert.ok(!('Sources' in withHealth({ status: 'later' })));
  assert.ok(!('Sources' in sections(overdueDocument)), "an earlier hub's decision says nothing of its sources");
});

// #2288: a decision on a row of an Entity joining a metric says the result it read, each value with its unit and definition
test('a row joining a metric', () => {
  const sections = decisionSections({
    id: 21, occurredAt: '2026-12-05T10:00:00Z', process: 'over-limit', message: 'P-1000: 1890', entityKey: 'P-1000',
    acked: false,
    evidence: { metrics: [{ name: 'open_by_customer', title: 'En cours par client', definition_version: 1, generation: 12,
      as_of: '2026-12-05T09:28:15.155782Z', computed_at: '2026-12-05T09:28:23.062105Z',
      values: [{ column: 'open_amount', measure: 'open_amount', value: 1890.00, unit: 'EUR',
        definition: 'sum(amount) where status~cours, by code' }] }] },
  });
  const joined = sections.find((s) => s.label === 'Métriques jointes');
  assert.ok(joined, 'a section of its own');
  assert.match(joined.lines[0], /^En cours par client · n° 12/);
  assert.ok(joined.lines.some((l) => l.startsWith('open_amount : 1') && l.endsWith('EUR')));
  assert.ok(joined.lines.includes('sum(amount) where status~cours, by code'));
});

// #2288: a row that read no result of a joined metric says so, never hides the metric
test('a row joining a metric with no result', () => {
  const sections = decisionSections({
    id: 22, occurredAt: '2026-12-05T10:00:00Z', process: 'p', message: 'm', entityKey: 'P-1000', acked: false,
    evidence: { metrics: [{ name: 'open_by_customer', title: 'En cours par client', definition_version: null,
      generation: null, as_of: null, computed_at: null,
      values: [{ column: 'open_amount', measure: 'open_amount', value: null, unit: null, definition: null }] }] },
  });
  const joined = sections.find((s) => s.label === 'Métriques jointes');
  assert.ok(joined);
  assert.equal(joined.lines[0], 'En cours par client · aucun résultat lu');
});

// #2369: « Métriques jointes » says each part of a definition once, by the first value of its metric that reads it, as
// « Pourquoi » does (#2362). A joined value's own expression is named by its measure; when the Entity calls it by another
// column and it was said above, the measure's name stands for it. A measure that reads nothing is cited whole, with no
// parts, as in « Pourquoi ».
const SOUS = ['formula(greatest(15 - couverture, 0))', 'couverture = formula(round(stock / conso, 1))',
  'stock = sum(stock)', 'conso = sum(conso_jour)', 'over: by article'];
const COVER = ['formula(round(stock / conso, 1))', 'stock = sum(stock)', 'conso = sum(conso_jour)', 'over: by article'];
const MANQUE_P = ['formula(round(jours_sous_seuil * conso, 0))', 'jours_sous_seuil = formula(greatest(15 - couverture, 0))',
  'conso = sum(conso_jour)', 'couverture = formula(round(stock / conso, 1))', 'stock = sum(stock)', 'over: by article'];
const parted = (column, measure, value, unit, parts) =>
  ({ column, measure, value, unit, definition: parts.join('; '), parts });
const cover = (name) => ({ name, title: 'Couverture', definition_version: 1, generation: 7,
  as_of: '2026-12-05T09:28:15Z', computed_at: '2026-12-05T09:28:23Z',
  values: [
    parted('jours_sous_seuil', 'jours_sous_seuil', 6, 'j', SOUS),
    parted('couverture_j', 'couverture', 9, 'j', COVER),
    parted('manque', 'manque', 72, 'u', MANQUE_P),
    { column: 'stock_u', measure: 'stock', value: 120, unit: 'u', definition: 'sum(stock), by article' },
  ] });
const rowDecision = (evidence) => ({ id: 26, occurredAt: '2026-12-05T10:00:00Z', process: 'p', message: 'm',
  entityKey: 'R-1', acked: false, evidence });

test('a joined metric says each part of its definitions once', () => {
  const lines = sections(rowDecision({ metrics: [cover('stock_cover')] }))['Métriques jointes'];
  assert.deepEqual(lines.slice(2), [
    'jours_sous_seuil : 6 j', SOUS.join('; '),
    // its formula and all it reads are said above: its measure's name, the Entity calling it couverture_j
    'couverture_j : 9 j', 'couverture',
    // its own formula is new; what it reads is said above
    'manque : 72 u', 'formula(round(jours_sous_seuil * conso, 0))',
    // a measure that reads nothing: whole, as in « Pourquoi »
    'stock_u : 120 u', 'sum(stock), by article',
  ]);
});

// two metrics may write the same text over other rows: a part is said once per metric
test('a part said under one joined metric is said again under another', () => {
  const lines = sections(rowDecision({ metrics: [cover('stock_cover'), cover('stock_cover_b')] }))['Métriques jointes'];
  assert.equal(lines.filter((l) => l === SOUS.join('; ')).length, 2);
});

// #2369: « Chiffres composés » says each part once across the formulas; a formula's own one is what another writes
// `<column> ← formula(…)`
test('composed figures say each part once across the formulas', () => {
  const CA = 'ca ← ef_ventes: sum(greatest(montant_ht, 0)), by commercial';
  const AVOIRS = 'avoirs ← ef_ventes: sum(-least(montant_ht, 0)), by commercial';
  const formula = (column, value, parts) => ({ column, value, unit: null, definition: parts.join('; '), parts });
  const lines = sections(rowDecision({ formulas: [
    formula('taux', 0.9, ['formula(net / ca)', 'net ← formula(ca - avoirs)', CA, AVOIRS]),
    formula('net', 900, ['formula(ca - avoirs)', CA, AVOIRS]),
    formula('marge', 300, ['formula(ca - cout)', CA, 'cout ← the row']),
  ] }))['Chiffres composés'];
  assert.deepEqual(lines, [
    'taux : 0,9', `formula(net / ca); net ← formula(ca - avoirs); ${CA}; ${AVOIRS}`,
    'net : 900',
    'marge : 300', 'formula(ca - cout); cout ← the row',
  ]);
});

// a decision stored before #2369: its joined values and formulas hand no parts, each definition whole
test('joined values and formulas without parts keep their whole definitions', () => {
  const whole = cover('stock_cover');
  whole.values.forEach((v) => delete v.parts);
  const lines = sections(rowDecision({ metrics: [whole],
    formulas: [{ column: 'taux', value: 1, unit: '%', definition: 'formula(a / b); a ← the row' }] }));
  assert.deepEqual(lines['Métriques jointes'].slice(2), ['jours_sous_seuil : 6 j', SOUS.join('; '),
    'couverture_j : 9 j', COVER.join('; '), 'manque : 72 u', MANQUE_P.join('; '), 'stock_u : 120 u',
    'sum(stock), by article']);
  assert.deepEqual(lines['Chiffres composés'], ['taux : 1 %', 'formula(a / b); a ← the row']);
});

// #2300: the figures composed on the Entity, after the joined metrics
test('composed figures are listed after the joined metrics', () => {
  const sections = decisionSections({
    id: 23, occurredAt: '2026-12-05T10:00:00Z', process: 'p', message: 'm', entityKey: 'P-1000', acked: false,
    evidence: {
      formulas: [{ column: 'taux_encaisse', value: 91.2, unit: '%', definition: 'round(paid / billed * 100, 1)' }],
      metrics: [{ name: 'billed_by_rep', title: 'Facturé', definition_version: 1, generation: 12,
        as_of: '2026-12-05T09:28:15.155782Z', computed_at: '2026-12-05T09:28:23.062105Z',
        values: [{ column: 'billed', measure: 'billed', value: 1000, unit: 'EUR', definition: 'sum(amount), by rep' }] }],
    },
  });
  const composed = sections.find((s) => s.label === 'Chiffres composés');
  assert.ok(composed, 'a section of its own');
  assert.equal(composed.lines[0], 'taux_encaisse : 91,2 %');
  assert.equal(composed.lines[1], 'round(paid / billed * 100, 1)');
  const labels = sections.map((s) => s.label);
  assert.ok(labels.includes('Métriques jointes'), 'the joined metric has its section');
  assert.ok(labels.indexOf('Chiffres composés') > labels.indexOf('Métriques jointes'), 'composed after joined');
});

test('composed figures: absent, not a list or non-objects show no section', () => {
  for (const formulas of [undefined, null, 'x', { a: 1 }, [1, 'x', null]]) {
    const sections = decisionSections({
      id: 24, occurredAt: '2026-12-05T10:00:00Z', process: 'p', message: 'm', entityKey: 'P-1000', acked: false,
      evidence: { formulas },
    });
    assert.equal(sections.find((s) => s.label === 'Chiffres composés'), undefined);
  }
});

// #2300: a definition is a line only when it is text with something in it
test('a blank or non-string definition prints no definition line', () => {
  for (const definition of ['   ', {}, 5, true]) {
    const sections = decisionSections({
      id: 25, occurredAt: '2026-12-05T10:00:00Z', process: 'p', message: 'm', entityKey: 'P-1000', acked: false,
      evidence: {
        formulas: [{ column: 'taux', value: 91.2, unit: '%', definition }],
        metrics: [{ name: 'billed_by_rep', title: 'Facturé', definition_version: 1, generation: 12,
          as_of: '2026-12-05T09:28:15Z', computed_at: '2026-12-05T09:28:23Z',
          values: [{ column: 'billed', measure: 'billed', value: 1000, unit: 'EUR', definition }] }],
      },
    });
    const composed = sections.find((s) => s.label === 'Chiffres composés');
    const joined = sections.find((s) => s.label === 'Métriques jointes');
    assert.deepEqual(composed.lines, ['taux : 91,2 %']);
    assert.equal(joined.lines.filter((l) => l.startsWith('billed')).length, 1);
    assert.ok(!joined.lines.some((l) => l === '   ' || l.includes('[object')), JSON.stringify(joined.lines));
  }
});

// #2304: a decision entered at the first result of a new period (roll: rearm) says the period it entered in — each
// entry that rolled, from its new start, in the order received — never a generation of the period before; an entry of
// an unexpected shape drops the section, as every section does.
test('sinceSaysANewPeriod', () => {
  const since = (entered_since) =>
    sections({ ...productOver4500, evidence: { ...productOver4500.evidence, entered_since } })['Depuis'];
  assert.deepEqual(since({ period_started: [{ entry: 'trimestre', start: '2026-10-01' }] }),
    ['nouvelle période : trimestre depuis le 2026-10-01']);
  assert.deepEqual(since({ period_started: [{ entry: 'trimestre', start: '2026-10-01' },
    { start: '2026-11-01', entry: 'mois' }] }),
  ['nouvelle période : trimestre depuis le 2026-10-01, mois depuis le 2026-11-01']);
  assert.deepEqual(since({ last_outside_generation: 417 }), ['condition non remplie au résultat 417']);
  for (const malformed of [{}, [], 'x', null, { trimestre: '2026-10-01' }, [1], [{ entry: 'mois', start: 1 }],
    [{ entry: 'mois', start: null }], [{ entry: 'mois' }], [{ start: '2026-11-01' }], [{ entry: 1, start: '2026-11-01' }],
    [{ entry: '', start: '2026-11-01' }],
    [{ entry: 'mois', start: '2026-11-01' }, { entry: 'trimestre', start: 'octobre' }],
    [{ entry: 'mois', start: '2026-11-01\nX' }]]) {
    assert.equal(since({ period_started: malformed }), undefined, JSON.stringify(malformed));
  }
});

// #2301: a band table's decision carries its band beside the evidence; « Palier » opens the detail.
const bandDecision = (band) => ({ ...withReading({}), band });
const bandLine = (line, holds, values = []) => ({ line, holds, values });
// a line's values: a list in the line's order — jsonb would re-sort an object's keys
const v = (column, value) => ({ column, value });

test('a band decision opens with Palier', () => {
  const d = bandDecision({ name: 'palier-2', from: 'hors-palier', move: 'rise', lines: [
    bandLine('ca>=120000', true, [v('ca', 130000)]), bandLine('marge>=10', false, [v('marge', 4)]), bandLine('delai<=5', null) ] });
  const all = decisionSections(d);
  assert.equal(all[0].label, 'Palier');
  assert.deepEqual(all[0].lines, ['palier-2 — monte depuis hors-palier',
    'ca>=120000 : vérifiée (ca 130000)', 'marge>=10 : non vérifiée (marge 4)', 'delai<=5 : inconnue']);
});

test('a when decision has no Palier section', () => {
  assert.ok(!decisionSections(productOver4500).some((x) => x.label === 'Palier'));
  assert.ok(!decisionSections(bandDecision('palier')).some((x) => x.label === 'Palier'));
  assert.ok(!decisionSections(bandDecision(null)).some((x) => x.label === 'Palier'));
  assert.ok(!decisionSections(bandDecision(['x'])).some((x) => x.label === 'Palier'));
});

test('a descent into no band lists the band left and the memberships', () => {
  const d = bandDecision({ name: 'hors-palier', from: 'palier-2', move: 'descent', lines: [],
    left: [bandLine('ca>=120000', false, [v('ca', 90000)])],
    membership: [{ band: 'palier-2', state: 'OUTSIDE' }, { band: 'palier-1', state: 'OUTSIDE' },
      { band: 'palier-0', state: 'OUTSIDE' }] });
  assert.deepEqual(sections(d)['Palier'], ['hors-palier — descend depuis palier-2',
    'A quitté palier-2', 'ca>=120000 : non vérifiée (ca 90000)',
    'palier-2 : dehors · palier-1 : dehors · palier-0 : dehors']);
});

test('a membership that is not a list says no band', () => {
  const d = bandDecision({ name: 'hors-palier', from: 'palier-2', move: 'descent', lines: [],
    membership: { 'palier-2': 'OUTSIDE' } });
  assert.deepEqual(sections(d)['Palier'], ['hors-palier — descend depuis palier-2']);
});

// #2327: a descent's facts, from the payloads a real Process over a real metric wrote (jsonb's key order): the band
// left, the lines that failed there, the band reached or none with every band's membership.
test('a captured descent of one line into no band', () => {
  const d = bandDecision({ from: 'palier-1', left: [bandLine('ca>=500', false, [v('ca', 300)])], move: 'descent',
    name: 'hors-palier', lines: [],
    membership: [{ band: 'palier-2', state: 'OUTSIDE' }, { band: 'palier-1', state: 'OUTSIDE' }] });
  assert.deepEqual(sections(d)['Palier'], ['hors-palier — descend depuis palier-1',
    'A quitté palier-1', 'ca>=500 : non vérifiée (ca 300)', 'palier-2 : dehors · palier-1 : dehors']);
});

test('a captured descent of two failing lines into no band', () => {
  const d = bandDecision({ from: 'palier-2', left: [bandLine('ca>=1000', false, [v('ca', 100)]),
    bandLine('taux_marge>=30', false, [v('taux_marge', 10)])], move: 'descent', name: 'hors-palier', lines: [],
  membership: [{ band: 'palier-2', state: 'OUTSIDE' }, { band: 'palier-1', state: 'OUTSIDE' }] });
  assert.deepEqual(sections(d)['Palier'], ['hors-palier — descend depuis palier-2', 'A quitté palier-2',
    'ca>=1000 : non vérifiée (ca 100)', 'taux_marge>=30 : non vérifiée (taux_marge 10)',
    'palier-2 : dehors · palier-1 : dehors']);
});

test('a captured descent into a band: the band reached with its line, the band left with the line that failed', () => {
  const d = bandDecision({ from: 'palier-2', left: [bandLine('ca>=1000', true, [v('ca', 1200)]),
    bandLine('taux_marge>=30', false, [v('taux_marge', 10)])], move: 'descent', name: 'palier-1',
  lines: [bandLine('ca>=500', true, [v('ca', 1200)])] });
  assert.deepEqual(sections(d)['Palier'], ['palier-1 — descend depuis palier-2', 'ca>=500 : vérifiée (ca 1200)',
    'A quitté palier-2', 'ca>=1000 : vérifiée (ca 1200)', 'taux_marge>=30 : non vérifiée (taux_marge 10)']);
});

test("a line's values in the list's order, its column then its operand", () => {
  const d = bandDecision({ name: 'palier-1', from: 'hors-palier', move: 'rise', lines: [
    bandLine('objectif<={ca}', true, [v('objectif', 100000), v('ca', 130000)]),
    bandLine('a>1', true, { a: 2 }), bandLine('b>1', true, [{ value: 2 }]) ] });
  assert.deepEqual(sections(d)['Palier'], ['palier-1 — monte depuis hors-palier',
    'objectif<={ca} : vérifiée (objectif 100000, ca 130000)', 'a>1 : vérifiée', 'b>1 : vérifiée']);
});

test('a malformed band leaves Palier out, as lm does', () => {
  const ok = { name: 'p', from: 'q', move: 'rise', lines: [] };
  for (const odd of [{ ...ok, name: '' }, { ...ok, name: 1 }, { ...ok, name: undefined }, { ...ok, from: '' },
    { ...ok, from: null }, { ...ok, move: 'sideways' }, { ...ok, move: 'Rise' }, { ...ok, move: undefined },
    { ...ok, lines: 'oops' }, { ...ok, lines: { a: 1 } }, { ...ok, lines: undefined }, { ...ok, lines: ['x'] },
    { ...ok, lines: null }, { ...ok, lines: [{}] }, { ...ok, lines: [{ line: '' }] }, { ...ok, lines: [{ line: 3 }] }]) {
    assert.ok(!decisionSections(bandDecision(odd)).some((x) => x.label === 'Palier'), JSON.stringify(odd));
  }
  assert.deepEqual(sections(bandDecision(ok))['Palier'], ['p — monte depuis q']);
});

test('a left that is not a list of lines, or on a rise, says no band left', () => {
  const descent = { name: 'p', from: 'q', move: 'descent', lines: [] };
  assert.deepEqual(sections(bandDecision({ ...descent, left: 'oops' }))['Palier'], ['p — descend depuis q']);
  assert.deepEqual(sections(bandDecision({ name: 'p', from: 'q', move: 'rise', lines: [],
    left: [bandLine('a>1', true)] }))['Palier'], ['p — monte depuis q']);
});

test('a band of an unexpected shape leaves its section out, not the others', () => {
  const d = bandDecision({ name: 'p', from: 'q', move: 'rise', lines: 'oops' });
  d.reading.conditions = [cond('a', '>', 1, { kind: 'numeric', value: '0' }, '<=')];
  const labels = decisionSections(d).map((x) => x.label);
  assert.ok(!labels.includes('Palier'));
  assert.ok(labels.includes('Pourquoi'));
});

test('a metric band decision without entered_since shows Palier and no Depuis row', () => {
  const d = bandDecision({ name: 'palier-1', from: 'palier-2', move: 'descent',
    lines: [bandLine('ca>=100', true, [v('ca', 150)])], left: [bandLine('ca>=200', false, [v('ca', 150)])] });
  d.evidence = { metric: { name: 'x', generation: 4 }, subject: { code: 'P-1' } };
  const s = sections(d);
  assert.ok('Palier' in s);
  assert.ok(!('Depuis' in s));
});

// #2411: a decision on a row says each value it read, with the unit and the instant its Entity's column declares, then
// the date of its data, as lm does; a metric decision's values are its reading's, never said twice.
const poolBasin = {
  id: 31, occurredAt: '2026-12-11T21:14:03Z', process: 'poolwater-chlorine-a', message: 'm', entityKey: 'BAS-D',
  acked: false, dataAsOfHeldBy: { connector: 'scenario-poolwater-platform-a', endpoint: 'last-readings' },
  evidence: {
    row: {
      values: [
        { column: 'free_chlorine', value: 0.9, unit: 'mg/L', observed_at: '2026-12-10T15:29:08Z' },
        { column: 'reading_valid_hours', value: 12, unit: null, observed_at: null },
        { column: 'site', value: 'Saint-Aubry', unit: null, observed_at: null },
      ],
      as_of: '2026-12-11T21:19:00Z', as_of_held_by: { connector: 'c1', endpoint: 'e1' },
    },
  },
};

test('a decision on a row says what it read, then as of when', () => {
  const s = sections(poolBasin);
  assert.equal(s['Valeurs lues'].length, 3);
  assert.match(s['Valeurs lues'][0], /^free_chlorine : 0,9 mg\/L · mesuré le \d{1,2} déc\. à \d{2}:\d{2}$/);
  assert.equal(s['Valeurs lues'][1], 'reading_valid_hours : 12');
  assert.equal(s['Valeurs lues'][2], 'site : Saint-Aubry');
  const asText = sections({ ...poolBasin, evidence: { row: { ...poolBasin.evidence.row,
    values: [{ column: 'free_chlorine', value: '0.3', unit: 'mg/L', observed_at: 'x\nforged' }] } } });
  assert.deepEqual(asText['Valeurs lues'], ['free_chlorine : 0.3 mg/L'], 'a text keeps its unit; not an instant: left out');
  assert.match(s['Données'][0],
    /^données du \d{1,2} déc\. à \d{2}:\d{2} \(source la plus ancienne : scenario-poolwater-platform-a\/last-readings\)$/);
  const undated = sections({ ...poolBasin, evidence: { row: { ...poolBasin.evidence.row, as_of: null } } });
  assert.equal(undated['Données'], undefined, 'a source attests nothing: no date, never a guess');
  assert.equal(sections(productOver4500)['Valeurs lues'], undefined, 'a metric decision: its reading says its values');
  assert.equal(sections(productOver4500)['Données'], undefined);
});

// #2426: a decision about a group names the members that put it there — how many held its lines, then each listed one
test('a group decision names its members, each on its line', () => {
  const members = { entity: 'FireDetector', read: 4, matched: 2, listed: [
    [{ column: 'detector', value: 'D-141', unit: null }, { column: 'last_heartbeat_at', value: '2026-12-12T05:50:00Z' }],
    [{ column: 'detector', value: 'D-143', unit: null }, { column: 'battery', value: 12, unit: '%' }],
  ] };
  assert.deepEqual(sections(rowDecision({ members }))['Membres'], [
    'FireDetector : 2 sur 4 lus',
    'detector : D-141 · last_heartbeat_at : 2026-12-12T05:50:00Z',
    'detector : D-143 · battery : 12 %',
  ]);
  assert.equal(sections(rowDecision({ members: { ...members, matched: 7 } }))['Membres'][0],
    'FireDetector : 7 sur 4 lus, les 2 premiers listés');
  assert.equal(sections(rowDecision({ members: { ...members, read: 10000, capped: true } }))['Membres'][0],
    'FireDetector : 2 sur les 10000 premiers lus');
  assert.equal(sections(rowDecision({}))['Membres'], undefined);
  assert.equal(sections(rowDecision({ members: 'x' }))['Membres'], undefined);
  // #2426 review: the unknown ones counted apart; members not read said, never guessed
  assert.equal(sections(rowDecision({ members: { ...members, unknown: 1 } }))['Membres'][0],
    'FireDetector : 2 sur 4 lus, 1 inconnu');
  assert.deepEqual(sections(rowDecision({ members: { entity: 'FireDetector', unread: 'the view could not be read' } }))['Membres'],
    ['FireDetector : non lus — the view could not be read']);
});

// #2702: a value past what JavaScript holds comes as its text, and reads as the figure it is, its margin beside it.
test('an amount past 2^53 keeps its digits and its formatting', () => {
  const s = sections({ ...withReading({}, cond('total', '>', '12345678901234567.8', { kind: 'numeric', value: '10' }, '<=', 'EUR')),
    evidence: { subject: {}, margin: { column: 'total', operator: '>', distance_inside: '12345678901234557.8' } } });
  const whole = (last) => `12${NNBSP}345${NNBSP}678${NNBSP}901${NNBSP}234${NNBSP}${last}`;
  assert.deepEqual(s['Pourquoi'], [`total > 10 : ${whole('567,80')} EUR, ${whole('557,80')} au-dessus du seuil`]);
});

// #2703: the hub as its door answers (GET /api/inbox): newest first, the open ones alone unless all=true, limit capped.
const hubOf = (decisions) => ({ json: async (url) => {
  const q = new URL(url, 'http://hub').searchParams;
  return decisions.filter((d) => q.get('all') === 'true' || !d.acked).sort((a, b) => b.id - a.id)
    .slice(0, Math.min(Number(q.get('limit')), 200));
} });
const decisions = (from, to, acked) => Array.from({ length: to - from + 1 }, (_, i) => ({ id: from + i, acked }));

test('an open decision older than 60 treated ones is listed first, and counted', async () => {
  const list = await listInbox(hubOf([...decisions(1, 2, false), ...decisions(3, 62, true)]), 'desk');
  assert.deepEqual(list.entries.slice(0, 2).map((d) => d.id), [2, 1]);
  assert.equal(openCount(list), 2);
  assert.equal(list.entries.length, 52, 'the 50 last treated ones follow');
});

test('51 open decisions are all listed and counted, and a treated one older than them is still shown', async () => {
  const list = await listInbox(hubOf([...decisions(1, 1, true), ...decisions(2, 52, false)]), 'desk');
  assert.equal(list.entries.length, 52);
  assert.equal(openCount(list), 51);
  assert.equal(list.more, false);
});

test('more open decisions than the door gives at once: the badge never says a smaller number', async () => {
  const hub = hubOf(decisions(1, 250, false));
  const list = await listInbox(hub, 'desk');
  assert.equal(openCount(list), '200+');
  assert.equal(openCount(await listOpen(hub, 'desk')), '200+', 'the boot says the same');
  assert.equal(openCount(treat(list, 250)), '199+', 'one treated: more still wait');
});

test('a decision treated between the two reads is listed once, treated, and hides no other', async () => {
  const open = decisions(1, 200, false);
  const api = { json: async (url) => (url.includes('all=true') ? [{ id: 200, acked: true }] : open) };
  const list = await listInbox(api, 'desk');
  assert.equal(list.entries.filter((d) => d.id === 200).length, 1);
  assert.equal(list.entries.at(-1).acked, true);
  assert.equal(openCount(list), '199+');
});

test('a treated decision keeps its place: the next one never comes under the same finger', () => {
  const list = { entries: decisions(1, 3, false), more: false };
  const after = treat(list, 1);
  assert.deepEqual(after.entries, [{ id: 1, acked: true }, { id: 2, acked: false }, { id: 3, acked: false }]);
  assert.equal(openCount(after), 2);
  assert.equal(list.entries[0].acked, false, 'the list before is left as it was');
});

test('the scope is the app\'s in both reads', async () => {
  const urls = [];
  await listInbox({ json: async (url) => { urls.push(url); return []; } }, 'a b');
  assert.deepEqual(urls, ['/api/inbox?limit=200&scope=a%20b', '/api/inbox?limit=200&all=true&scope=a%20b']);
});

// #2708: one « Traiter » that fails is said on its card; the list, the badge and the other cards stay.
test('a decision that could not be treated says why on its own card, and a new try clears it', () => {
  const list = { entries: decisions(1, 3, false), more: true };
  const said = { status: 'error', kind: 'error', message: 'le hub ne répond pas' };
  const after = refuseTreat(list, 2, said);
  assert.deepEqual(after.entries.map((e) => e.refusal), [undefined, said, undefined]);
  assert.equal(openCount(after), '3+');
  assert.equal(refuseTreat(after, 2, null).entries[1].refusal, null);
  // two tries of one decision, one passed and one failed: treated, in either order
  assert.deepEqual(treat(after, 2).entries[1], { id: 2, acked: true });
  assert.deepEqual(refuseTreat(treat(list, 2), 2, said).entries[1], { id: 2, acked: true });
});

// ── #2708, review of #2795: « Traiter » outlives the screen it was pressed on ──

/** A hub whose answers land when the test says so: each call waits in `calls`, by its url. */
function slowHub() {
  const calls = [];
  return {
    json: (url) => new Promise((resolve, reject) => { calls.push({ url, resolve, reject }); }),
    answerLast(part, value) { return this.answer(part, value, calls.findLastIndex((c) => c.url.includes(part))); },
    async answer(part, value, at = calls.findIndex((c) => c.url.includes(part))) {
      assert.notEqual(at, -1, `no call to ${part}`);
      const [call] = calls.splice(at, 1);
      if (value instanceof Error) call.reject(value); else call.resolve(value);
      await new Promise((r) => setTimeout(r, 0));
    },
    /** The two reads of one list: what waits, then the last ones. */
    async list(open) { await this.answer('limit=200&scope', open); await this.answer('all=true', open); },
  };
}

/** The Décisions tab as its screen sees it: `list` is what it draws, `badge` what the tab bar wears. */
function tab(desk, api, seen) {
  const screen = { list: null, error: null };
  screen.leave = desk.open({ api, scope: 'desk', onList: (l) => { screen.list = l; }, onError: (e) => { screen.error = e; },
    onBadge: (n) => { seen.badge = n; }, onNews: (n) => { screen.news = n; } });
  return screen;
}

const OPEN = 'limit=200&scope';   // the read of what waits
/** One read in the background, answered with `entries`. */
async function look(desk, api, badge, entries) { desk.look(api, 'desk', badge); await api.answer(OPEN, entries); }

const two = () => [{ id: 1, acked: false }, { id: 2, acked: false }];
const drawn = (screen) => screen.list.entries.map((e) => (e.acked ? `${e.id} treated` : `${e.id} open`));

async function pressedThenLeft() {
  const api = slowHub(), desk = createDesk(), seen = {};
  const first = tab(desk, api, seen);
  await api.list(two());
  desk.treat(api, 1);
  first.leave();
  return { api, desk, seen, first };
}

test('back on the tab before the 200: the new list, landed first, then shows the decision treated', async () => {
  const { api, desk, seen, first } = await pressedThenLeft();
  const back = tab(desk, api, seen);
  await api.list(two());
  assert.deepEqual(drawn(back), ['1 open', '2 open']);
  await api.answer('/1/ack', {});
  assert.deepEqual(drawn(back), ['1 treated', '2 open'], 'in its place');
  assert.equal(seen.badge, 1);
  assert.deepEqual(drawn(first), ['1 open', '2 open'], 'the screen left is not written to');
});

test('back on the tab, the 200 first: a list read before it does not reopen the decision', async () => {
  const { api, desk, seen } = await pressedThenLeft();
  const back = tab(desk, api, seen);
  await api.answer('/1/ack', {});
  assert.equal(back.list, null, 'its own list is still on its way');
  assert.equal(seen.badge, 1);
  await api.list(two());
  assert.deepEqual(drawn(back), ['1 treated', '2 open']);
  assert.equal(seen.badge, 1);
});

test('the tab left for good: the badge still goes down', async () => {
  const { api, seen } = await pressedThenLeft();
  assert.equal(seen.badge, 2);
  await api.answer('/1/ack', {});
  assert.equal(seen.badge, 1);
});

test('a start-up count read before the 200 does not count the decision again', async () => {
  const { api, desk } = await pressedThenLeft();
  let badge = null;
  desk.look(api, 'desk', (count) => { badge = count; });
  await api.answer('/1/ack', {});
  await api.answer(OPEN, two());
  assert.equal(badge, 1);
});

test('a failure landing on the screen come back to is said on its card, and moves no badge', async () => {
  const { api, desk, seen } = await pressedThenLeft();
  const back = tab(desk, api, seen);
  await api.answer('/1/ack', Object.assign(new Error('Réseau indisponible'), { kind: 'error' }));
  await api.list(two());
  assert.equal(back.list.entries[0].refusal.message, 'Réseau indisponible');
  assert.equal(seen.badge, 2);
  desk.treat(api, 1);
  assert.equal(back.list.entries[0].refusal, undefined, 'a new try clears it');
  await api.answer('/1/ack', Object.assign(new Error('encore'), { kind: 'error' }));
  back.leave();
  const later = tab(desk, api, seen);
  await api.list(two());
  assert.equal(later.list.entries[0].refusal, undefined, 'another visit starts clean');
});

test('a failure landing with the tab left is said once it is come back to, then no more', async () => {
  const { api, desk, seen } = await pressedThenLeft();
  await api.answer('/1/ack', new Error('Réseau indisponible'));
  const back = tab(desk, api, seen);
  await api.list(two());
  assert.equal(back.list.entries[0].refusal.message, 'Réseau indisponible');
  back.leave();
  const later = tab(desk, api, seen);
  await api.list(two());
  assert.equal(later.list.entries[0].refusal, undefined);
});

test('a lost session says nothing on the card', async () => {
  const { api, desk, seen } = await pressedThenLeft();
  const back = tab(desk, api, seen);
  await api.list(two());
  await api.answer('/1/ack', Object.assign(new Error('401'), { kind: 'auth' }));
  assert.equal(back.list.entries[0].refusal, undefined);
  assert.equal(seen.badge, 2);
});

test('a list landing once its screen is left writes nothing, nor does its failure', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const first = tab(desk, api, seen);
  first.leave();
  await api.list(two());
  assert.equal(first.list, null);
  assert.equal(seen.badge, undefined);
  const second = tab(desk, api, seen);
  second.leave();
  await api.answer('limit=200&scope', new Error('down'));
  assert.equal(second.error, null);
});

// ── #2865: the app left open reads what waits again; the cards drawn never move under a finger (#2708) ──

test('decisions that came since are counted on the badge and announced, the cards on screen left alone', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const screen = tab(desk, api, seen);
  const badge = (n) => { seen.badge = n; };
  await api.list(two());
  await look(desk, api, badge, two());
  assert.deepEqual([seen.badge, screen.news], [2, 0], 'nothing new');
  await look(desk, api, badge, [{ id: 4, acked: false }, { id: 3, acked: false }, { id: 2, acked: false }]);
  assert.equal(seen.badge, 3, 'what waits now: 1 was treated elsewhere');
  assert.equal(screen.news, 2);
  assert.deepEqual(drawn(screen), ['1 open', '2 open'], 'the cards stay where they are');
  desk.treat(api, 2);
  await api.answer('/2/ack', {});
  assert.equal(seen.badge, 2, 'the new ones still count');
  assert.deepEqual(drawn(screen), ['1 open', '2 treated']);
});

test('past 200 open, a decision treated lets an older one in: no news', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const screen = tab(desk, api, seen);
  await api.list([{ id: 9, acked: false }, { id: 8, acked: false }]);
  await look(desk, api, () => {}, [{ id: 8, acked: false }, { id: 3, acked: false }]);
  assert.equal(screen.news, 0);
});

test('with the tab not shown, or its list still on its way, the count goes to the badge alone', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const badge = (n) => { seen.badge = n; };
  await look(desk, api, badge, Array.from({ length: 200 }, (_, i) => ({ id: i + 1, acked: false })));
  assert.equal(seen.badge, '200+');
  desk.look(api, 'desk', badge);
  const screen = tab(desk, api, seen);
  await api.answer(OPEN, two());
  assert.deepEqual([seen.badge, screen.news], [2, undefined]);
});

// ── two reads may cross: the clock's and the one made when the app comes back (#2938 review) ──

test('an answer overtaken by a later one changes neither the badge nor the news', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const screen = tab(desk, api, seen);
  const badge = (n) => { seen.badge = n; };
  await api.list(two());
  desk.look(api, 'desk', badge);
  desk.look(api, 'desk', badge);
  await api.answerLast(OPEN, [{ id: 3, acked: false }, ...two()]);
  assert.deepEqual([seen.badge, screen.news], [3, 1]);
  await api.answer(OPEN, two());
  assert.deepEqual([seen.badge, screen.news], [3, 1], 'asked first, landed last');
});

test('a later read that fails leaves the earlier one its say', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const badge = (n) => { seen.badge = n; };
  desk.look(api, 'desk', badge);
  desk.look(api, 'desk', badge).catch(() => {});
  await api.answerLast(OPEN, new Error('down'));
  await api.answer(OPEN, two());
  assert.equal(seen.badge, 2);
});

test('the list of the screen, overtaken by a background read, is drawn; the badge and the news stay the later ones', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  const screen = tab(desk, api, seen);
  desk.look(api, 'desk', (n) => { seen.badge = n; });
  await api.answerLast(OPEN, [{ id: 3, acked: false }, ...two()]);
  await api.list(two());
  assert.deepEqual(drawn(screen), ['1 open', '2 open']);
  assert.deepEqual([seen.badge, screen.news], [3, 1]);
});

test('a background read overtaken by the list of the screen says nothing', async () => {
  const api = slowHub(), desk = createDesk(), seen = {};
  desk.look(api, 'desk', (n) => { seen.badge = n; });
  const screen = tab(desk, api, seen);
  await api.answerLast(OPEN, [{ id: 3, acked: false }, ...two()]);
  await api.answer('all=true', []);
  assert.deepEqual([seen.badge, screen.news], [3, 0]);
  await api.answer(OPEN, two());
  assert.deepEqual([seen.badge, screen.news], [3, 0]);
});
