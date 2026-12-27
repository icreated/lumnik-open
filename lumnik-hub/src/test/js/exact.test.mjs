import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { parseJson, isExact, exactFigure } from '../../main/resources/META-INF/resources/app/src/exact.mjs';
import { createApi } from '../../main/resources/META-INF/resources/app/src/api.mjs';
import { createViews, titleCell, viewCell } from '../../main/resources/META-INF/resources/app/src/views.mjs';
import { figure, moved } from '../../main/resources/META-INF/resources/app/src/format.mjs';
import { groupLine, measure } from '../../main/resources/META-INF/resources/app/src/metrics.mjs';
import { numberFormat, setLocale } from '../../main/resources/META-INF/resources/app/src/locale.mjs';

afterEach(() => setLocale(null));
const NNBSP = '\u202f';

// #2702: the two pallets of the audit. Each opens its own record.
const PALLETS = { '340123450000000018': 'Palette A', '340123450000000025': 'Palette B' };

test('two 18-digit codes are listed apart, and each opens its own record', async () => {
  const asked = [];
  const fetchFn = async (url) => {
    const key = new URL(url, 'http://hub').searchParams.get('key');
    asked.push(key);
    const body = key === null
      ? `{"rows":[${Object.entries(PALLETS).map(([k, n]) => `{"sscc":${k},"name":"${n}"}`).join(',')}]}`
      : `{"title":"${PALLETS[key] ?? 'no record'}","fields":[{"name":"sscc","value":${key}}]}`;
    return { ok: true, status: 200, text: async () => body };
  };
  const views = createViews(createApi({ token: () => 't', onAuthLost: () => {}, fetchFn }), 'stock');
  const { rows } = await views.render('kind: View');
  assert.deepEqual(rows.map((r) => viewCell(r, { name: 'sscc' }).text), Object.keys(PALLETS));
  assert.equal(titleCell({ sscc: rows[0].sscc }, [{ name: 'sscc' }]).text, '340123450000000018');
  for (const row of rows) {
    const record = await views.detail('kind: View', row.sscc);
    assert.equal(record.title, row.name);
    assert.equal(record.fields[0].value, String(row.sscc));
  }
  assert.deepEqual(asked.slice(1), Object.keys(PALLETS));
});

test('a number JavaScript holds is a number, one past it is its text', () => {
  const read = (literal) => parseJson(`{"v":${literal}}`).v;
  for (const [literal, n] of [['9007199254740991', 9007199254740991], ['-9007199254740991', -9007199254740991], ['0', 0],
    ['1200.50', 1200.5], ['0.1', 0.1], ['33.3333333333333333', 33.333333333333336], ['1.0E30', 1e30], ['-2e-7', -2e-7],
    ['0.00000000000000001', 1e-17]]) assert.equal(read(literal), n, literal);
  for (const literal of ['9007199254740993', '-9007199254740993', '340123450000000018', '12345678901234567.89',
    '1' + '0'.repeat(40)]) assert.equal(read(literal), literal);
});

test('digits inside a text are left alone, whatever surrounds them', () => {
  const value = { a: 'n° 340123450000000018, "340123450000000025" \\', '340123450000000018': ['\\"', 'x:9007199254740993,'], b: [1, null, true] };
  assert.deepEqual(parseJson(JSON.stringify(value)), value);
  assert.deepEqual(parseJson('[9007199254740993,{"k":[-9007199254740993]}, 5]'), ['9007199254740993', { k: ['-9007199254740993'] }, 5]);
});

test('a body that is no JSON is refused as before, and a long text is read in one pass', () => {
  for (const bad of ['', 'x', '{"a":340123450000000018', '{"a":"b', '01']) assert.throws(() => parseJson(bad), SyntaxError);
  const long = JSON.stringify({ t: '\\"'.repeat(500_000) });
  assert.equal(parseJson(long).t.length, 1_000_000);
  assert.throws(() => parseJson('"' + 'a\\n'.repeat(300_000)), SyntaxError);
});

test('a figure past what JavaScript holds keeps its digits, grouped in the locale', () => {
  assert.equal(measure('12345678901234567.8', 'EUR'), `12${NNBSP}345${NNBSP}678${NNBSP}901${NNBSP}234${NNBSP}567,80 EUR`);
  assert.equal(measure('-340123450000000018', null), `-340${NNBSP}123${NNBSP}450${NNBSP}000${NNBSP}000${NNBSP}018`);
  assert.equal(measure('12345678901234567.8912', 'kg'), `12${NNBSP}345${NNBSP}678${NNBSP}901${NNBSP}234${NNBSP}567,8912 kg`);
  setLocale('en-US');
  assert.equal(exactFigure('12345678901234567.89', numberFormat()), '12,345,678,901,234,567.89');
  assert.deepEqual(moved({ values: { w: '9007199254740993' }, units: { w: 'g' } }, 'w'), { value: '9007199254740993', unit: 'g' });
  assert.equal(figure('9007199254740993'), '9,007,199,254,740,993');
  assert.deepEqual(groupLine({ code: '340123450000000018', total: '9007199254740993' }, ['code', 'total'],
    { measures: [{ column: 'total', unit: 'EUR' }] }), { keys: '340123450000000018', values: ['9,007,199,254,740,993.00 EUR'.replace(/ /g, '\u00a0')] });
});

test('ordinary amounts keep their formatting, and an ordinary text is no figure', () => {
  assert.equal(measure(315383.7, 'EUR'), `315${NNBSP}383,70 EUR`);
  assert.equal(measure(1200, 'JPY'), `1${NNBSP}200 JPY`);
  for (const v of ['', 'A1', '12', '1 000 000 000 000 000 000', '340123450000000018 ', null, 5]) assert.equal(isExact(v), false, String(v));
  assert.equal(measure('abc', 'EUR'), '—');
});
