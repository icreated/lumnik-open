import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { parseJson, isExact, exactFigure } from '../../main/resources/META-INF/resources/app/src/exact.mjs';
import { createApi } from '../../main/resources/META-INF/resources/app/src/api.mjs';
import { createViews, shownDetail, titleCell, viewCell } from '../../main/resources/META-INF/resources/app/src/views.mjs';
import { figure, moved } from '../../main/resources/META-INF/resources/app/src/format.mjs';
import { splitRows } from '../../main/resources/META-INF/resources/app/src/map.mjs';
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

// #2885 review: a view over a source table, where the hub writes a decimal as a JSON number. The body is the hub's own
// text: a figure given as a string would never have met the parser. Java writes a numeric 0.0000001 as 1E-7.
const viewsOver = (body) => createViews(createApi({ token: () => 't', onAuthLost: () => {},
  fetchFn: async (url) => ({ ok: true, status: 200, text: async () => body[url.includes('/detail') ? 'detail' : 'render'] }) }), 'sales');

for (const [sent, shown, stored = sent] of [
  ['1234.12345678901234567890', `1${NNBSP}234,12345678901234567890`],
  ['1234.50', `1${NNBSP}234,50`],
  ['77.00', '77,00'],
  ['0.00', '0,00'],
  ['-0.10', '-0,10'],
  ['0.0000001', '0,0000001'],
  ['1E-7', '0,0000001', '0.0000001'],
  ['-1.50E-7', '-0,000000150', '-0.000000150'],
  ['1.2345678901234567890E-8', '0,000000012345678901234567890', '0.000000012345678901234567890'],
]) test(`${sent} of a view's body reaches the cell, its tooltip and its record with its digits`, async () => {
  const views = viewsOver({
    render: `{"columns":[{"name":"code","kind":"text"},{"name":"amount","kind":"number","unit":"EUR"}],`
      + `"rows":[{"code":"C-1","amount":${sent}}]}`,
    detail: `{"title":"C-1","fields":[{"name":"amount","value":${sent},"unit":"EUR"}]}`,
  });
  const { columns, rows } = await views.render('kind: View');
  const title = `stocké : ${stored} EUR`;
  assert.deepEqual(viewCell(rows[0], columns[1]), { text: `${shown} EUR`, title });
  const field = shownDetail(await views.detail('kind: View', 'C-1'), columns).fields[0];
  assert.deepEqual([field.value, field.title], [shown, title]);
});

test("a view's decimal key is shown and sent back as the hub wrote it, a very small one too", async () => {
  for (const key of ['12.50', '1E-40', '1.0E-7', '0.1234567890123456789012345678901234567890']) {
    const { columns, rows } = await viewsOver({ render: `{"columns":[{"name":"ref","kind":"number"}],"rows":[{"ref":${key}}]}` }).render('kind: View');
    assert.equal(viewCell(rows[0], columns[0], null).text, key);
    assert.equal(String(rows[0].ref), key);
  }
});

// #2956 review: PostgreSQL writes a double 77, 1e-40 and 1e-07; Java writes it 77.0, 1.0E-40 and 1.0E-7.
test('a double column reads as the number it is: no zero Java added, a key the hub finds', async () => {
  const column = (name, pgType) => `{"name":"${name}","kind":"number","pgType":"${pgType}"}`;
  const views = viewsOver({
    render: `{"columns":[${column('ref', 'DOUBLE PRECISION')},${column('year', 'real')},${column('small', 'double precision')}],`
      + '"rows":[{"ref":1.0E-40,"year":2024.0,"small":1.0E-7},{"ref":77.0,"year":null,"small":"NaN"}]}',
    detail: '{"fields":[{"name":"ref","value":77.0},{"name":"year","value":2024.0},{"name":"small","value":1.0E-7},{"name":"gone","value":1.50}]}',
  });
  const { columns, rows } = await views.render('kind: View');
  assert.deepEqual(rows.map((r) => String(r.ref)), ['1e-40', '77']);
  assert.deepEqual(rows.map((r) => columns.map((c, i) => viewCell(r, c, i === 0 ? null : c.kind).text)), [['1e-40', '2024', '0,0000001'], ['77', '—', 'NaN']]);
  const { fields } = shownDetail(await views.detail('kind: View', '77'), columns);
  assert.deepEqual(fields.map((f) => String(f.value)), ['77', '2024', '0,0000001', '1.50']);
});

test("a point of a view's map stays a pair of numbers", async () => {
  const { rows } = await viewsOver({ render: '{"rows":[{"code":"C-1","_map":{"lat":48.0,"lon":2.3522219}},'
    + '{"code":"C-2","_map":{"lat":-9.5,"lon":1.0E-5}},{"code":"C-3","_map":null}]}' }).render('kind: View');
  assert.deepEqual(splitRows(rows).placed.map((p) => [p.lat, p.lon]), [[48, 2.3522219], [-9.5, 0.00001]]);
});

test('with every digit asked for, a decimal is its text, and a whole number JavaScript holds a number', () => {
  const read = (literal) => parseJson(`{"v":${literal}}`, { decimals: true }).v;
  for (const literal of ['0.1', '1200.50', '33.3333333333333333', '100.00000000000000000000', '9007199254740993',
    '1E-7', '1.50E-40']) {
    assert.equal(read(literal), literal);
  }
  for (const [literal, n] of [['0', 0], ['77', 77], ['-5', -5], ['1.0E30', 1e30], ['1.2345678E7', 12345678],
    ['9007199254740991', 9007199254740991]]) assert.equal(read(literal), n, literal);
});

test('a small figure is written without its exponent up to two digits of it', () => {
  for (const [stored, text] of [['12.3E-1', '1,23 kg'], ['1e-07', '0,0000001 kg'], [1.5e-7, '0,00000015 kg'], ['-2E-3', '-0,002 kg'],
    ['1E-400', '1E-400 kg'], ['1e+21', '1e+21 kg']]) assert.equal(viewCell({ w: stored }, { name: 'w', unit: 'kg', kind: 'number' }).text, text);
  assert.deepEqual(viewCell({ w: '1.0E-7', _display: { values: { w: '2.2E-7' }, units: { w: 'lb' } } }, { name: 'w', unit: 'kg', kind: 'number' }),
    { text: '0,00000022 lb', title: 'stocké : 0.00000010 kg' });
});

test('a converted figure of a view keeps every digit too', async () => {
  const fetchFn = async () => ({ ok: true, status: 200, text: async () =>
    '{"rows":[{"w":1.5,"_display":{"values":{"w":1234.12345678901234567890},"units":{"w":"kg"}}}]}' });
  const { rows } = await createViews(createApi({ token: () => 't', onAuthLost: () => {}, fetchFn }), 'stock').render('kind: View');
  assert.deepEqual(viewCell(rows[0], { name: 'w', unit: 't', kind: 'number' }),
    { text: `1${NNBSP}234,12345678901234567890 kg`, title: 'stocké : 1.5 t' });
});
