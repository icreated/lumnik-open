import { test } from 'node:test';
import assert from 'node:assert/strict';
import { decisionSections, getDecision, settle, groupOrder, explainDecision, explanationOf, offersExplanation, settleExplanation }
  from '../../main/resources/META-INF/resources/app/src/inbox.mjs';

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

test('the action is offered only with a model there and a metric decision', () => {
  assert.equal(offersExplanation(productOver4500, true), true);
  for (const explains of [false, undefined, 'true', 1]) assert.equal(offersExplanation(productOver4500, explains), false);
  assert.equal(offersExplanation({ ...productOver4500, evidence: undefined }, true), false);
  assert.equal(offersExplanation({ ...productOver4500, evidence: { subject: {} } }, true), false);
  assert.equal(offersExplanation({ ...productOver4500, evidence: { metric: 'x' } }, true), false);
  assert.equal(offersExplanation(null, true), false);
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
