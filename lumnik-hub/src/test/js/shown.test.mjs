import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { figure, moved, rowUnit, shownCell, storedTitle } from '../../main/resources/META-INF/resources/app/src/format.mjs';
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

