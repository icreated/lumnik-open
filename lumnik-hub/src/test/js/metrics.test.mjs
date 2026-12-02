import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  scopeMetrics, probeMetrics, classQuery, bar, shareText, classSentence, capSentence, partitionLabel, MAX_CHIPS,
  groupLine, unclassifiedText, windowSentence,
} from '../../main/resources/META-INF/resources/app/src/metrics.mjs';

const NNBSP = ' '; // fr-FR's thousands separator
const NBSP = '\u00a0'; // what holds a group line's value in one piece

const SUMMARIES = [
  { name: 'products_abc', scope: 'desk', status: 'valid', cuts: ['abc_class'] },
  { name: 'open_orders', scope: 'desk', status: 'valid', cuts: [] },
  { name: 'stock_abc', scope: 'stock', status: 'valid', cuts: ['abc_class'] },
  { name: 'old_abc', scope: 'desk', status: 'invalid', invalidReason: 'column amount is gone', cuts: ['abc_class'] },
  { name: 'legacy', scope: 'desk', status: 'valid' },
];

test('scopeMetrics: the app scope\'s metrics with a cut, in list order, an invalid one kept', () => {
  assert.deepEqual(scopeMetrics(SUMMARIES, 'desk').map((m) => m.name), ['products_abc', 'old_abc']);
  assert.deepEqual(scopeMetrics(SUMMARIES, 'nowhere'), []);
  assert.deepEqual(scopeMetrics(null, 'desk'), []);
});

test('probeMetrics: worth showing only with a valid metric of the scope that has a cut', async () => {
  const api = (list) => ({ json: async (path, opts) => { assert.equal(path, '/api/metrics'); assert.equal(opts.method, 'GET'); return list; } });
  assert.equal(await probeMetrics(api(SUMMARIES), 'desk'), true);
  assert.equal(await probeMetrics(api(SUMMARIES.filter((m) => m.name !== 'products_abc')), 'desk'), false);
  assert.equal(await probeMetrics(api([]), 'desk'), false);
});

test('classQuery: the unclassified of a cut by their own parameter (#2249), then the partition keys', () => {
  assert.equal(classQuery({ entry: 'xyz', label: null, selector: {} }), 'unclassified=xyz');
  assert.equal(classQuery({ entry: 'abc_class', label: null, selector: { warehouse: 'W 1' } }),
    'unclassified=abc_class&within.warehouse=W%201');
});

test('classQuery: the cut and label, then every partition key from its selector, each part encoded', () => {
  assert.equal(classQuery({ entry: 'abc_class', label: 'A', selector: {} }), 'class=abc_class%3AA');
  assert.equal(classQuery({ entry: 'abc_class', label: 'A', selector: { warehouse: 'W:1&x=y' } }),
    'class=abc_class%3AA&within.warehouse=W%3A1%26x%3Dy');
  assert.equal(classQuery({ entry: 'abc_class', label: 'A', selector: { warehouse: '' } }),
    'class=abc_class%3AA&within.warehouse=');
  assert.equal(classQuery({ entry: 'q', label: 'TOP', selector: { warehouse: null, day: '2026-08-01' } }),
    'class=q%3ATOP&withinNull=warehouse&within.day=2026-08-01');
});

test('bar: a width only for a finite share in [0, 100], never a clamped lie', () => {
  assert.deepEqual(bar(86.55), { width: '86.55%' });
  assert.deepEqual(bar(0), { width: '0%' });
  assert.deepEqual(bar(100), { width: '100%' });
  assert.deepEqual(bar('36.36'), { width: '36.36%' });
  for (const out of [125, -25, null, undefined, NaN, Infinity, 'x']) assert.equal(bar(out), null, String(out));
});

test('shareText: one decimal with a French comma, a dash for none', () => {
  assert.equal(shareText(86.55), '86,6 %');
  assert.equal(shareText(36), '36 %');
  assert.equal(shareText('0'), '0 %');
  assert.equal(shareText(-12.5), '-12,5 %');
  assert.equal(shareText(null), '—');
  assert.equal(shareText(undefined), '—');
});

test('classSentence: the class size, its share of the groups and of the value, with no noun', () => {
  assert.equal(classSentence({ count: 4, countShare: 36.36, share: 86.55 }),
    '4 · 36,4 % du nombre → 86,6 % de la valeur');
  assert.equal(classSentence({ count: 1480, countShare: 64.81, share: null }),
    `1${NNBSP}480 · 64,8 % du nombre → — de la valeur`);
});

test('capSentence: says how many of the class are shown, only when cut', () => {
  assert.equal(capSentence(1000, 1480), `1${NNBSP}000 premiers sur 1${NNBSP}480`);
  assert.equal(capSentence(4, 4), null);
  assert.equal(capSentence(0, 0), null);
});

test('partitionLabel: the keys joined, null as a dash, the empty string named', () => {
  assert.equal(partitionLabel({ warehouse: 'W1' }), 'W1');
  assert.equal(partitionLabel({ warehouse: 'W1', month: '2026-08' }), 'W1 · 2026-08');
  assert.equal(partitionLabel({ warehouse: null }), '—');
  assert.equal(partitionLabel({ warehouse: '' }), '(vide)');
  assert.equal(partitionLabel({}), '');
  assert.equal(partitionLabel(undefined), '');
});

test('MAX_CHIPS: past twelve partitions, a select replaces the chips', () => {
  assert.equal(MAX_CHIPS, 12);
});

const DEFINITION = {
  measures: [{ column: 'order_value', unit: 'EUR' }, { column: 'orders', unit: null }],
  across: [{ entry: 'abc_class', columns: [{ column: 'abc_class' }, { column: 'abc_class_count' }] }],
};

test('groupLine: a group\'s keys, then each measure named, with its unit; never an across column', () => {
  const row = { code: 'P-1008', order_value: 4100, orders: 1, abc_class: 'A', abc_class_count: 4, _disputed: 0 };
  assert.deepEqual(groupLine(row, ['code', 'order_value', 'orders', 'abc_class', 'abc_class_count', '_disputed'], DEFINITION),
    { keys: 'P-1008', values: [`order_value${NBSP}4${NNBSP}100,00${NBSP}EUR`, `orders${NBSP}1`] });
  assert.deepEqual(groupLine({ warehouse: 'W1', code: null, order_value: null, orders: 0 },
    ['warehouse', 'code', 'order_value', 'orders'], DEFINITION), { keys: 'W1 · —', values: [`order_value${NBSP}—`, `orders${NBSP}0`] });
});

test('groupLine: one measure needs no name, as before', () => {
  const one = { measures: [{ column: 'order_value', unit: 'EUR' }], across: [] };
  assert.deepEqual(groupLine({ code: 'P-1008', order_value: 4100 }, ['code', 'order_value'], one),
    { keys: 'P-1008', values: [`4${NNBSP}100,00${NBSP}EUR`] });
});

// #2195: the lab scenario's line read "48 lots · 2 400 lots"; each value now says its measure, the cut's first
const LAB = {
  measures: [{ column: 'lots_nc', unit: 'lots' }, { column: 'lots', unit: 'lots' }],
  across: [{ entry: 'nc_quartile', definition: 'quantile(lots_nc, bounds [25, 50, 75], labels [Q4, Q3, Q2, Q1]) within site, prior headcount, null unclassified', columns: [{ column: 'nc_quartile' }] }],
};

test('groupLine: two measures of one unit are told apart, the measure the cut reads first', () => {
  const row = { site: 'Lyon', instrument: 'LYO-HPLC-02', lots: 2400, lots_nc: 48, nc_quartile: 'Q4' };
  assert.deepEqual(groupLine(row, ['site', 'instrument', 'lots_nc', 'lots', 'nc_quartile'], LAB, ['site'], 'lots_nc'),
    { keys: 'LYO-HPLC-02', values: [`lots_nc${NBSP}48${NBSP}lots`, `lots${NBSP}2${NNBSP}400${NBSP}lots`] });
  const reversed = { ...LAB, measures: [...LAB.measures].reverse() };
  assert.deepEqual(groupLine(row, ['site', 'instrument', 'lots', 'lots_nc', 'nc_quartile'], reversed, ['site'], 'lots_nc').values,
    [`lots_nc${NBSP}48${NBSP}lots`, `lots${NBSP}2${NNBSP}400${NBSP}lots`]);
});

test('groupLine: the partition keys the chip already says are left out', () => {
  assert.deepEqual(groupLine({ status: 'EN LITIGE', code: 'P-1008', order_value: 4100, orders: 1 },
    ['status', 'code', 'order_value', 'orders'], DEFINITION, ['status']),
    { keys: 'P-1008', values: [`order_value${NBSP}4${NNBSP}100,00${NBSP}EUR`, `orders${NBSP}1`] });
});

// #2199: "315 383,7 EUR" read as a typo; an amount in a currency the runtime knows has that currency's decimals
test('groupLine: a currency\'s amount keeps its decimals, any other unit is as before', () => {
  const value = (unit, n) => groupLine({ code: 'X', v: n }, ['code', 'v'], { measures: [{ column: 'v', unit }], across: [] }).values[0];
  assert.equal(value('EUR', 315383.7), `315${NNBSP}383,70${NBSP}EUR`);
  assert.equal(value('EUR', 901500), `901${NNBSP}500,00${NBSP}EUR`);
  assert.equal(value('USD', 1145.4), `1${NNBSP}145,40${NBSP}USD`);
  assert.equal(value('JPY', 1200), `1${NNBSP}200${NBSP}JPY`, 'a currency without cents gets none');
  assert.equal(value('EUR', 1.859), `1,859${NBSP}EUR`, 'more digits than the cent are kept, as before');
  assert.equal(value('EUR', 0.005), `0,005${NBSP}EUR`);
  assert.equal(value('JPY', 2.5), `2,5${NBSP}JPY`, 'a currency without cents loses no digit either');
  assert.equal(value('kg', 12.5), `12,5${NBSP}kg`);
  assert.equal(value('h', 1160), `1${NNBSP}160${NBSP}h`);
  assert.equal(value('eur', 12.5), `12,5${NBSP}eur`, 'a code is written as ISO 4217 writes it');
  assert.equal(value('ABC', 12.5), `12,5${NBSP}ABC`, 'three capitals are not a currency the runtime knows');
  assert.equal(value('EUR', null), '—');
});

test('unclassifiedText: the groups left out of the cut, counted', () => {
  assert.equal(unclassifiedText(0), '0 non classé');
  assert.equal(unclassifiedText(1), '1 non classé');
  assert.equal(unclassifiedText(3), '3 non classés');
});

// #2248: an over_time entry's columns are the group's statistics and its series' proofs, never its keys
const SERIES = {
  measures: [{ column: 'quantite', unit: 'u' }],
  across: [],
  overTime: [{ entry: 'demande', of: 'quantite', period: { unit: 'week', column: 'ordered_on', zone: 'Europe/Paris' }, horizon: 12,
    columns: [
      { column: 'demande_mean', unit: 'u', role: 'statistic' }, { column: 'demande_stddev', unit: 'u', role: 'statistic' },
      { column: 'demande_period_start', unit: null, role: 'proof' }, { column: 'demande_period_end', unit: null, role: 'proof' },
      { column: 'demande_period_count', unit: null, role: 'proof' }, { column: 'demande_coverage_as_of', unit: null, role: 'proof' }] }],
};

test('groupLine: never keys an over_time column; its statistics follow the measures, named', () => {
  const row = { article: 'A-1', quantite: 30, demande_mean: 7.5, demande_stddev: 4.33, demande_period_start: '2026-11-02',
    demande_period_end: '2026-11-23', demande_period_count: 4, demande_coverage_as_of: '2026-12-02T10:00:00Z', _disputed: 0 };
  assert.deepEqual(groupLine(row, Object.keys(row), SERIES), {
    keys: 'A-1',
    values: [`quantite${NBSP}30${NBSP}u`, `demande_mean${NBSP}7,5${NBSP}u`, `demande_stddev${NBSP}4,33${NBSP}u`],
  });
});

test('windowSentence: each entry\'s window, the coverage read in its zone', () => {
  assert.deepEqual(windowSentence(SERIES, '2026-11-22T23:30:00Z'),
    ['demande : 12 semaines complètes avant la couverture du 23/11/2026']);
  assert.deepEqual(windowSentence({ overTime: [{ ...SERIES.overTime[0], horizon: 1, period: { unit: 'month', zone: 'UTC' } }] }, null),
    ['demande : le mois complet avant la couverture, aucune encore']);
  assert.deepEqual(windowSentence({ measures: [] }, '2026-11-22T23:30:00Z'), []);
});

// #2249: the xyz class reads with its numbers: the letter, its cv, then the statistics; a proof is never shown
const XYZ = {
  measures: [{ column: 'quantite', unit: 'u' }],
  overTime: [{ entry: 'xyz', labels: ['X', 'Y', 'Z'], period: { unit: 'week', column: 'ordered_on', zone: 'UTC' }, horizon: 12,
    columns: [
      { column: 'xyz', unit: null, role: 'class' }, { column: 'xyz_cv', unit: null, role: 'statistic' },
      { column: 'xyz_mean', unit: 'u', role: 'statistic' }, { column: 'xyz_stddev', unit: 'u', role: 'statistic' },
      { column: 'xyz_negative_periods', unit: null, role: 'proof', explainsUnclassified: true },
      { column: 'xyz_period_count', unit: null, role: 'proof', explainsUnclassified: true }] }],
};

test('groupLine: the xyz class with its cv, before the statistics; an empty class says so', () => {
  const row = { article: 'A-1', quantite: 120, xyz: 'Z', xyz_cv: 2.2361, xyz_mean: 10, xyz_stddev: 22.36,
    xyz_negative_periods: 0, xyz_period_count: 12, _disputed: 0 };
  assert.deepEqual(groupLine(row, Object.keys(row), XYZ), {
    keys: 'A-1',
    values: [`quantite${NBSP}120${NBSP}u`, `xyz${NBSP}Z`, `xyz_cv${NBSP}2,2361`, `xyz_mean${NBSP}10${NBSP}u`,
      `xyz_stddev${NBSP}22,36${NBSP}u`],
  });
  // an empty class says why with its proofs, in the view's order: none below 0; three periods, under the 8 a class needs
  assert.deepEqual(groupLine({ ...row, xyz: null, xyz_period_count: 3 }, Object.keys(row), XYZ).values.slice(1, 5),
    [`xyz${NBSP}non${NBSP}classé`, `xyz_negative_periods${NBSP}0`, `xyz_period_count${NBSP}3`, `xyz_cv${NBSP}2,2361`]);
  // the cv the hub classed, to its 4 decimals: X under 0.5 never reads 0,5
  assert.deepEqual(groupLine({ ...row, xyz: 'X', xyz_cv: 0.4999 }, Object.keys(row), XYZ).values.slice(1, 3),
    [`xyz${NBSP}X`, `xyz_cv${NBSP}0,4999`]);
});

test('groupLine: an empty class reads the proofs its preset marks, whatever they are named (#2249)', () => {
  const series = {
    measures: [{ column: 'q', unit: null }],
    overTime: [{ entry: 'sb', labels: ['SMOOTH', 'LUMPY'], columns: [
      { column: 'sb', unit: null, role: 'class' },
      { column: 'sb_active_periods', unit: null, role: 'proof', explainsUnclassified: true },
      { column: 'sb_period_count', unit: null, role: 'proof' }] }],
  };
  const row = { k: 'A', q: 3, sb: null, sb_active_periods: 2, sb_period_count: 12 };
  assert.deepEqual(groupLine(row, Object.keys(row), series).values,
    [`q${NBSP}3`, `sb${NBSP}non${NBSP}classé`, `sb_active_periods${NBSP}2`]);
});

test('groupLine: a marked statistic, or a class marked by mistake, shows once, beside the empty class (#2249)', () => {
  const series = {
    measures: [{ column: 'q', unit: null }],
    overTime: [{ entry: 'sb', labels: ['SMOOTH', 'LUMPY'], columns: [
      { column: 'sb', unit: null, role: 'class', explainsUnclassified: true },
      { column: 'sb_mean', unit: 'u', role: 'statistic' },
      { column: 'sb_rate', unit: null, role: 'statistic', explainsUnclassified: true },
      { column: 'sb_period_count', unit: null, role: 'proof' }] }],
  };
  const row = { k: 'A', q: 3, sb: null, sb_mean: 2, sb_rate: 0.5, sb_period_count: 12 };
  assert.deepEqual(groupLine(row, Object.keys(row), series).values,
    [`q${NBSP}3`, `sb${NBSP}non${NBSP}classé`, `sb_rate${NBSP}0,5`, `sb_mean${NBSP}2${NBSP}u`]);
});
