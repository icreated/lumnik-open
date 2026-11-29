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
