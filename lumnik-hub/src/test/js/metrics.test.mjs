import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import {
  scopeMetrics, probeMetrics, classQuery, bar, shareText, classSentence, capSentence, partitionLabel, MAX_CHIPS,
  groupLine, unclassifiedText, windowSentence, amount, measure, sameSelector, samePlace,
} from '../../main/resources/META-INF/resources/app/src/metrics.mjs';
import { setLocale } from '../../main/resources/META-INF/resources/app/src/locale.mjs';

afterEach(() => setLocale(null));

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
  assert.equal(shareText(86.55), `86,6${NBSP}%`);
  assert.equal(shareText(36), `36${NBSP}%`);
  assert.equal(shareText('0'), `0${NBSP}%`);
  assert.equal(shareText(-12.5), `-12,5${NBSP}%`);
  assert.equal(shareText(null), '—');
  assert.equal(shareText(undefined), '—');
});

test('classSentence: the class size, its share of the groups and of the value, with no noun', () => {
  assert.equal(classSentence({ count: 4, countShare: 36.36, share: 86.55 }),
    `4 · 36,4${NBSP}% du nombre → 86,6${NBSP}% de la valeur`);
  assert.equal(classSentence({ count: 1480, countShare: 64.81, share: null }),
    `1${NNBSP}480 · 64,8${NBSP}% du nombre → — de la valeur`);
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

// #2865: « 0 mg/L » stood in a decision that said the limit was exceeded; the rule is lm's (output.readable)
test('a measure is never cut to zero: 4 decimals, 2 for a share, three significant digits for a small one', () => {
  assert.equal(measure(0.00025, 'mg/L'), '0,00025 mg/L');
  assert.equal(measure(-0.00025, 'mg/L'), '-0,00025 mg/L');
  assert.equal(measure(0.00004, null), '0,00004');
  assert.equal(measure(0.00005, null), '0,00005');
  assert.equal(measure(0.00123456, null), '0,00123', 'three significant digits at least');
  assert.equal(measure(0.0123456, null), '0,0123');
  assert.equal(measure(1.23456, 'kg'), '1,2346 kg');
  assert.equal(measure(36.3636, '%'), '36,36 %');
  assert.equal(measure(0.004, '%'), '0,004 %');
  assert.equal(measure(0.00001, 'EUR'), '0,00001 EUR');
  assert.equal(measure(1e-30, 'mol'), `0,${'0'.repeat(29)}1 mol`);
  assert.equal(measure(0, 'mg/L'), '0 mg/L');
  assert.equal(measure(0, 'EUR'), '0,00 EUR');
});

test('a partition read again is found by its keys, not by its place', () => {
  const parts = [{ selector: { city: 'Lyon' } }, { selector: { city: null } }, {}];
  assert.equal(sameSelector(parts, { city: null }), 1);
  assert.equal(sameSelector(parts, { city: 'Paris' }), -1);
  assert.equal(sameSelector(parts, undefined), 2);
});

test('the partition and the cut on screen are found again by their names, each on its own (#2938 review)', () => {
  const part = (city, ...entries) => ({ selector: { city }, cuts: entries.map((entry) => ({ entry })) });
  const before = [part('Lyon', 'A', 'B'), part('Nice', 'A', 'B')];
  const place = { partition: 1, cut: 1 };   // Nice, B
  assert.deepEqual(samePlace(before, [part('Lyon', 'B', 'A'), part('Nice', 'B', 'A')], place), { partition: 1, cut: 0, kept: true });
  assert.deepEqual(samePlace(before, [part('Nice', 'B')], place), { partition: 0, cut: 0, kept: true });
  assert.deepEqual(samePlace(before, [part('Lyon', 'A', 'B')], place), { partition: 0, cut: 1, kept: false }, 'Nice is gone');
  assert.deepEqual(samePlace(before, [part('Lyon', 'A'), part('Nice', 'A')], place), { partition: 1, cut: 0, kept: false }, 'B is gone');
  assert.deepEqual(samePlace(before, [], place), { partition: 0, cut: 0, kept: false });
  assert.deepEqual(samePlace([], before, { partition: 0, cut: 0 }), { partition: 0, cut: 0, kept: false }, 'nothing was on screen');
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

// #2524: the tenant's locale writes each figure and each day; the words stay the app's
test('en-US: a measure, an amount, a share and a day, as the tenant reads them', () => {
  setLocale('en-US');
  assert.equal(measure(1234.5, 'kg'), '1,234.5 kg');
  assert.equal(amount(315383.7, 'EUR'), '315,383.70');
  assert.equal(amount(1200, 'JPY'), '1,200');
  assert.equal(shareText(86.55), '86.6%');
  assert.deepEqual(windowSentence(SERIES, '2026-11-22T23:30:00Z'),
    ['demande : 12 semaines complètes avant la couverture du 11/23/26']);
});

test('windowSentence: each entry\'s window, the coverage read in its zone', () => {
  assert.deepEqual(windowSentence(SERIES, '2026-11-22T23:30:00Z'),
    ['demande : 12 semaines complètes avant la couverture du 23/11/2026']);
  assert.deepEqual(windowSentence({ overTime: [{ ...SERIES.overTime[0], horizon: 1, period: { unit: 'month', zone: 'UTC' } }] }, null),
    ['demande : le mois complet avant la couverture, aucune encore']);
  assert.deepEqual(windowSentence({ measures: [] }, '2026-11-22T23:30:00Z'), []);
});

// #2333: a season names its months in French, « d’ » before a vowel, one month alone
test('windowSentence: a season reads its months', () => {
  const entry = (season, horizon) => ({ overTime: [{ ...SERIES.overTime[0], entry: 'sb', horizon, season }] });
  assert.deepEqual(windowSentence(entry({ from: 3, to: 8 }, 26), '2026-12-01T10:00:00Z'),
    ['sb : 26 semaines complètes de mars à août avant la couverture du 01/12/2026']);
  assert.deepEqual(windowSentence(entry({ from: 4, to: 8 }, 20), '2026-12-01T10:00:00Z'),
    ['sb : 20 semaines complètes d\u2019avril à août avant la couverture du 01/12/2026']);
  assert.deepEqual(windowSentence(entry({ from: 7, to: 7 }, 4), null),
    ['sb : 4 semaines complètes de juillet avant la couverture, aucune encore']);
  assert.deepEqual(windowSentence(entry({ from: 10, to: 1 }, 1), null),
    ['sb : la semaine complète d\u2019octobre à janvier avant la couverture, aucune encore']);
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

test('groupLine: a small statistic without a unit is no zero (#2865)', () => {
  const series = { measures: [], overTime: [{ entry: 'sb', labels: ['SMOOTH'], columns: [
    { column: 'sb_rate', unit: null, role: 'statistic' }] }] };
  assert.deepEqual(groupLine({ sb_rate: 0.00003 }, ['sb_rate'], series).values, ['0,00003']);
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

// #2304: a periods entry's columns are never a group's keys; its windows are stated from the first row
const PERIODS_DEF = {
  measures: [{ column: 'ca', unit: '€' }],
  periods: [{ entry: 'trimestre', columns: [
    { column: 'trimestre_ca_current', unit: '€', role: 'current' }, { column: 'trimestre_ca_previous', unit: '€', role: 'previous' },
    { column: 'trimestre_growth', unit: '%', role: 'formula' }, { column: 'trimestre_current_start', role: 'bound' },
    { column: 'trimestre_current_end', role: 'bound' }, { column: 'trimestre_previous_start', role: 'bound' },
    { column: 'trimestre_previous_end', role: 'bound' }, { column: 'trimestre_days', role: 'days' },
    { column: 'trimestre_coverage_as_of', role: 'coverage' }] }],
};
const PERIODS_ROW = { article: 'A-1', ca: 10, trimestre_ca_current: 5, trimestre_ca_previous: 4, trimestre_growth: 25,
  trimestre_current_start: '2026-10-01', trimestre_current_end: '2026-12-08', trimestre_previous_start: '2026-07-01',
  trimestre_previous_end: '2026-09-08', trimestre_days: 68, trimestre_coverage_as_of: '2026-12-07T10:00:00Z' };

test('groupLine: never keys a periods column, whatever its role', () => {
  const g = groupLine(PERIODS_ROW, Object.keys(PERIODS_ROW), PERIODS_DEF);
  assert.equal(g.keys, 'A-1');
});

test('windowSentence: states both windows of each periods entry from the first row', () => {
  assert.deepEqual(windowSentence(PERIODS_DEF, null, PERIODS_ROW),
    ['trimestre : en cours [2026-10-01, 2026-12-08), précédente [2026-07-01, 2026-09-08), 68 jours complets']);
  assert.deepEqual(windowSentence(PERIODS_DEF, null, { ...PERIODS_ROW, trimestre_days: 1 }),
    ['trimestre : en cours [2026-10-01, 2026-12-08), précédente [2026-07-01, 2026-09-08), 1 jour complet']);
});

test('windowSentence: no first row, or null bounds, is no window yet', () => {
  assert.deepEqual(windowSentence(PERIODS_DEF, null, undefined), ['trimestre : aucune fenêtre encore']);
  assert.deepEqual(windowSentence(PERIODS_DEF, null, { ...PERIODS_ROW, trimestre_current_start: null }),
    ['trimestre : aucune fenêtre encore']);
});

test('windowSentence: covered, yet no first row, is no group to read — never no window', () => {
  assert.deepEqual(windowSentence(PERIODS_DEF, '2026-12-07T10:00:00Z', undefined), ['trimestre : aucun groupe à lire']);
  assert.deepEqual(windowSentence(PERIODS_DEF, '2026-12-07T10:00:00Z', null), ['trimestre : aucun groupe à lire']);
  // a row read with a coverage says its windows, as without one
  assert.deepEqual(windowSentence(PERIODS_DEF, '2026-12-07T10:00:00Z', PERIODS_ROW),
    ['trimestre : en cours [2026-10-01, 2026-12-08), précédente [2026-07-01, 2026-09-08), 68 jours complets']);
});
