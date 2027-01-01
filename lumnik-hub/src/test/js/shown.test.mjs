import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { cellKind, figure, moved, rowUnit, shownCell, storedTitle } from '../../main/resources/META-INF/resources/app/src/format.mjs';
import { hitView, recordToDetail } from '../../main/resources/META-INF/resources/app/src/search.mjs';
import { viewCell, shownDetail, titleCell } from '../../main/resources/META-INF/resources/app/src/views.mjs';
import { groupLine } from '../../main/resources/META-INF/resources/app/src/metrics.mjs';
import { setLocale } from '../../main/resources/META-INF/resources/app/src/locale.mjs';

// #2524 (2/2): a figure the tenant's display converts reads converted, in the locale, with the unit shown; the value
// as stored, with its unit, is in the title (settled with Sergey on 2026-12-16). The rest reads as stored.

const NNBSP = ' ';
const NBSP = ' ';
const LB = { values: { weight: 27.6 }, units: { weight: 'lb' } };

afterEach(() => setLocale(null));

test('figure: the hub\'s rounding kept, in the locale', () => {
  assert.equal(figure(4409.25), `4${NNBSP}409,25`);
  assert.equal(figure(3.67437), '3,67437');
  setLocale('en-US');
  assert.equal(figure(4409.25), '4,409.25');
});

test('moved: what a display block moves of a name, or nothing', () => {
  assert.deepEqual(moved(LB, 'weight'), { value: 27.6, unit: 'lb' });
  for (const [block, name] of [[LB, 'code'], [null, 'weight'], [{}, 'weight'], [{ values: { weight: 'x' }, units: { weight: 'lb' } }, 'weight'],
    [{ values: { weight: 1 }, units: { weight: '' } }, 'weight'], [{ values: { weight: 1 }, units: {} }, 'weight']])
    assert.equal(moved(block, name), null, JSON.stringify([block, name]));
});

test('rowUnit: as written, or read from the row\'s own column', () => {
  assert.equal(rowUnit('kg', {}), 'kg');
  assert.equal(rowUnit('{chlore_unite}', { chlore_unite: ' g/L ' }), 'g/L');
  for (const row of [{}, { chlore_unite: '' }, { chlore_unite: '  ' }, { chlore_unite: 3 }])
    assert.equal(rowUnit('{chlore_unite}', row), null, JSON.stringify(row));
  for (const written of [null, undefined, '', '   ']) assert.equal(rowUnit(written, {}), null);
});

test('shownCell: converted with the stored one in the title, else as stored with its unit', () => {
  assert.deepEqual(shownCell('12.5', 'kg', { value: 27.6, unit: 'lb' }), { text: '27,6 lb', title: 'stocké : 12.5 kg' });
  assert.deepEqual(shownCell('12.5', 'kg', null), { text: '12.5 kg', title: null });
  assert.deepEqual(shownCell(null, 'kg', null), { text: '—', title: null });
  assert.deepEqual(shownCell('A1', null, null), { text: 'A1', title: null });
  assert.equal(storedTitle('12.5 kg'), 'stocké : 12.5 kg');
});

test('a search hit: the field the display moves reads converted, the stored one in its title', () => {
  const v = hitView({ entity: 'Item', key: 'A1', fields: { code: 'A1', weight: '12.5' }, display: LB }, {}, { Item: { weight: 'kg' } });
  const weight = v.fields.find((f) => f.name === 'weight');
  assert.deepEqual(weight.segments, [{ text: '27,6', hit: false }]);
  assert.equal(weight.unit, 'lb');
  assert.equal(weight.title, 'stocké : 12.5 kg');
  const code = v.fields.find((f) => f.name === 'code');
  assert.equal(code.title, null);
  const plain = hitView({ entity: 'Item', key: 'A1', fields: { weight: '12.5' } }, {}, { Item: { weight: 'kg' } });
  assert.equal(plain.fields[0].unit, 'kg');
  assert.equal(plain.fields[0].title, null);
});

test('a record opened from a hit: _display is no field, the field it moves reads converted', () => {
  const sheet = recordToDetail('Item', 'A1', [{ code: 'A1', weight: '12.5', _conflicts: '{}', _display: LB }], {},
    { Item: { weight: 'kg' } });
  assert.deepEqual(sheet.payload.fields.map((f) => f.name), ['code', 'weight']);
  const weight = sheet.payload.fields[1];
  assert.deepEqual([weight.value, weight.unit, weight.title], ['27,6', 'lb', 'stocké : 12.5 kg']);
  assert.equal(sheet.payload.fields[0].title, null);
});

test('a view\'s cell: its row\'s converted figure, else as stored with the column\'s unit, its row\'s when read per row', () => {
  assert.deepEqual(viewCell({ weight: '12.5', _display: LB }, { name: 'weight', unit: 'kg' }),
    { text: '27,6 lb', title: 'stocké : 12.5 kg' });
  assert.deepEqual(viewCell({ chlore: '3', chlore_unite: 'mg/L' }, { name: 'chlore', unit: '{chlore_unite}' }),
    { text: '3 mg/L', title: null });
  assert.deepEqual(viewCell({ chlore: '3' }, { name: 'chlore', unit: '{chlore_unite}' }), { text: '3', title: null });
  assert.deepEqual(viewCell({ sku: 'A' }, { name: 'sku' }), { text: 'A', title: null });
  setLocale('en-US');
  assert.deepEqual(viewCell({ weight: '12.5', _display: LB }, { name: 'weight', unit: 'kg' }),
    { text: '27.6 lb', title: 'stocké : 12.5 kg' });
});

test('one record of a view: a field the display moves reads converted, the stored one in its title', () => {
  const d = shownDetail({ title: 'T', key: 'A', fields: [
    { name: 'weight', label: 'Poids', value: '1500', unit: 'kg', display: { value: 3307, unit: 'lb' } },
    { name: 'chlore', label: 'Chlore', value: '3', unit: 'mg/L' },
    { name: 'sku', label: 'SKU', value: 'A' }] });
  assert.deepEqual(d.fields[0], { name: 'weight', label: 'Poids', value: `3${NNBSP}307`, unit: 'lb', title: 'stocké : 1500 kg' });
  assert.deepEqual(d.fields[1], { name: 'chlore', label: 'Chlore', value: '3', unit: 'mg/L', title: null });
  assert.deepEqual(d.fields[2], { name: 'sku', label: 'SKU', value: 'A', title: null });
  assert.equal(d.title, 'T');
});

test('a metric group: the measure the display moves reads converted, the stored one in its title', () => {
  const definition = { measures: [{ column: 'kilos', unit: 'kg' }, { column: 'orders', unit: null }], across: [] };
  const g = groupLine({ code: 'A', kilos: 2000, orders: 3 }, ['code', 'kilos', 'orders'], definition, [], null,
    { values: { kilos: 4409 }, units: { kilos: 'lb' } });
  assert.deepEqual(g.values, [`kilos${NBSP}4${NNBSP}409${NBSP}lb`, `orders${NBSP}3`]);
  assert.deepEqual(g.titles, [`stocké : 2${NNBSP}000 kg`, null]);
  assert.ok(!('titles' in groupLine({ code: 'A', kilos: 2000 }, ['code', 'kilos'], definition)), 'no display, as before');
});

// #2533 review: a value promoted to a title reads as its field does — the key alone stays as stored
test('a card\'s or a map point\'s title: its second column as its cell reads, converted; else its key', () => {
  const columns = [{ name: 'sku' }, { name: 'weight', unit: 'kg' }];
  assert.deepEqual(titleCell({ sku: 'A', weight: '12.5', _display: LB }, columns), { text: '27,6 lb', title: 'stocké : 12.5 kg' });
  assert.deepEqual(titleCell({ sku: 'A', weight: '12.5' }, columns), { text: '12.5 kg', title: null });
  assert.deepEqual(titleCell({ sku: 'A', weight: null }, columns), { text: 'A', title: null });
  assert.deepEqual(titleCell({ sku: 'A' }, [{ name: 'sku' }]), { text: 'A', title: null });
  assert.deepEqual(titleCell({ sku: 'A', label: '' }, [{ name: 'sku' }, { name: 'label' }]), { text: '', title: null });
});

test('a search hit whose title field the display moves: the heading reads converted, the stored one in its title', () => {
  const v = hitView({ entity: 'Item', key: 'A1', title: '12.5', titleField: 'weight', fields: { code: 'A1', weight: '12.5' },
    display: LB }, {}, { Item: { weight: 'kg' } });
  assert.equal(v.heading, '27,6 lb');
  assert.deepEqual(v.headingSegments, [{ text: '27,6 lb', hit: false }]);
  assert.equal(v.headingTitle, 'stocké : 12.5 kg');
  assert.ok(!v.fields.some((f) => f.name === 'weight'), 'the title field is not said twice');
  const plain = hitView({ entity: 'Item', key: 'A1', title: 'Pompe', titleField: 'label', fields: { label: 'Pompe' } }, {}, {});
  assert.equal(plain.heading, 'Pompe');
  assert.equal(plain.headingTitle, null);
});


// ── #2885: a number as stored is written in the locale too: "3.333 EUR" read as three thousand in German ─────────

const number = (unit) => ({ name: 'n', kind: 'number', unit });
const written = (value, unit) => viewCell({ n: value }, number(unit)).text;

test('a stored number is written in the locale, every digit kept, the exact one in its title', () => {
  assert.equal(written('9999999999.99'), `9${NNBSP}999${NNBSP}999${NNBSP}999,99`);
  assert.equal(written(-1234567.8), `-1${NNBSP}234${NNBSP}567,8`);
  assert.deepEqual(viewCell({ n: '1234.50' }, number('EUR')), { text: `1${NNBSP}234,50 EUR`, title: 'stocké : 1234.50 EUR' });
  assert.deepEqual(viewCell({ n: 77 }, number('kg')), { text: '77 kg', title: null });
  setLocale('de-DE');
  assert.equal(written(3.333, 'EUR'), '3,333 EUR');
  assert.equal(written('77.00'), '77,00');
  assert.equal(written('-0.05'), '-0,05');
  assert.equal(written('1234.12345678901234567890', 'kg'), '1.234,12345678901234567890 kg');
  assert.equal(written('0.00000000000000000000001'), '0,00000000000000000000001');
  setLocale('ar-EG');
  assert.equal(written('1234.50', 'kg'), '\u0661\u066c\u0662\u0663\u0664\u066b\u0665\u0660 kg');   // its own digits, all of them
});

test('a whole number with no unit stays as stored: it may be a code or a year', () => {
  for (const v of [2026, '2026', '1000231', '340123450000000018', 0, '-5']) assert.equal(written(v), String(v));
  assert.equal(written('2721760', 'lb'), `2${NNBSP}721${NNBSP}760 lb`);
  // a unit read per row: a row that says none has none
  assert.equal(viewCell({ n: '1200' }, number('{u}')).text, '1200');
  assert.equal(viewCell({ n: '1200', u: ' EUR ' }, number('{u}')).text, `1${NNBSP}200 EUR`);
});

test('what is no plain number stays as stored, and so does a number in a column of another kind', () => {
  for (const v of ['1e-400', 1e-300, 1e30, '1.0E30', 'NaN', 'Infinity', '', '   ', ' 12.5 ', '1,5', 'n/a', '.5', true]) {
    assert.deepEqual(viewCell({ n: v }, number()), { text: String(v), title: null }, String(v));
  }
  for (const v of [null, undefined]) assert.deepEqual(viewCell({ n: v }, number('kg')), { text: '—', title: null });
  for (const kind of ['text', 'choice', 'date', undefined]) {
    assert.deepEqual(viewCell({ n: '1234.5' }, { name: 'n', kind, unit: 'kg' }), { text: '1234.5 kg', title: null }, String(kind));
  }
});

test('the key is shown as stored, in the table, on a card and in its record', () => {
  const columns = [{ name: 'n', kind: 'number', unit: 'kg' }, { name: 'amount', kind: 'number', unit: 'EUR' }];
  assert.deepEqual(viewCell({ n: '1234.5' }, columns[0], cellKind(columns, columns[0])), { text: '1234.5 kg', title: null });
  assert.equal(titleCell({ n: '1234.5', amount: null }, columns).text, '1234.5');
  assert.equal(titleCell({ n: '1234.5', amount: '3.333' }, columns).text, '3,333 EUR');
  const { fields } = shownDetail({ fields: [{ name: 'n', value: '1234.5', unit: 'kg' }, { name: 'amount', value: '1234.5', unit: 'EUR' },
    { name: 'gone', value: '1234.5' }, { name: 'n', value: null }] }, columns);
  assert.deepEqual(fields[0], { name: 'n', value: '1234.5', unit: 'kg', title: null });
  assert.deepEqual(fields[1], { name: 'amount', value: `1${NNBSP}234,5`, unit: 'EUR', title: 'stocké : 1234.5 EUR' });
  assert.deepEqual(fields[2], { name: 'gone', value: '1234.5', title: null });
  assert.equal(fields[3].value, null);
});
