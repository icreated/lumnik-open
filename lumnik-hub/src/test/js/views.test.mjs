import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createViews, createDetailOpener } from '../../main/resources/META-INF/resources/app/src/views.mjs';

function fakeApi(jsonResult, textResult) {
  const jsonCalls = [];
  const textCalls = [];
  return {
    json: async (path, opts) => { jsonCalls.push({ path, opts }); return jsonResult; },
    text: async (path, accept) => { textCalls.push({ path, accept }); return textResult; },
    jsonCalls,
    textCalls,
  };
}

test('list(): GET /api/views?scope= with the scope encoded', async () => {
  const api = fakeApi([{ name: 'stock-view', scope: 'sto ck', title: 'Stock' }]);
  const views = createViews(api, 'sto ck');

  const result = await views.list();

  assert.deepEqual(result, [{ name: 'stock-view', scope: 'sto ck', title: 'Stock' }]);
  assert.equal(api.jsonCalls.length, 1);
  assert.equal(api.jsonCalls[0].path, '/api/views?scope=sto%20ck');
  assert.deepEqual(api.jsonCalls[0].opts, { method: 'GET' });
});

test('yaml(): api.text on /api/views/{name} with the name encoded, Accept application/yaml', async () => {
  const api = fakeApi(undefined, 'title: Stock\nfields: []\n');
  const views = createViews(api, 'stock');

  const raw = await views.yaml('sto ck view');

  assert.equal(raw, 'title: Stock\nfields: []\n');
  assert.equal(api.textCalls.length, 1);
  assert.equal(api.textCalls[0].path, '/api/views/sto%20ck%20view');
  assert.equal(api.textCalls[0].accept, 'application/yaml');
});

test('render(): no filters → no query string, POSTs the yaml body', async () => {
  const api = fakeApi({ title: 'Stock', columns: [], rows: [] });
  const views = createViews(api, 'stock');

  const result = await views.render('title: Stock\n');

  assert.deepEqual(result, { title: 'Stock', columns: [], rows: [] });
  assert.equal(api.jsonCalls.length, 1);
  assert.equal(api.jsonCalls[0].path, '/api/views/render');
  assert.deepEqual(api.jsonCalls[0].opts, { yaml: 'title: Stock\n', decimals: true });
});

test('render(): 1 filter → ?filter=<encoded>', async () => {
  const api = fakeApi({ rows: [] });
  const views = createViews(api, 'stock');

  await views.render('title: Stock\n', ['montant>1000']);

  assert.equal(api.jsonCalls[0].path, '/api/views/render?filter=montant%3E1000');
});

test('render(): 2 filters → joined with & in order, each encoded independently', async () => {
  const api = fakeApi({ rows: [] });
  const views = createViews(api, 'stock');

  await views.render('title: Stock\n', ['montant>1000', 'statut=ouvert']);

  assert.equal(
    api.jsonCalls[0].path,
    '/api/views/render?filter=montant%3E1000&filter=statut%3Douvert',
  );
});

test('render(): defaults filters to [] when omitted (same as no filters)', async () => {
  const api = fakeApi({ rows: [] });
  const views = createViews(api, 'stock');

  await views.render('title: Stock\n');

  assert.equal(api.jsonCalls[0].path, '/api/views/render');
});

test('detail(): POST /api/views/detail?key= with the key encoded and the yaml body', async () => {
  const api = fakeApi({ title: 'Fiche', key: 'C 200', fields: [] });
  const views = createViews(api, 'stock');

  const result = await views.detail('title: Stock\n', 'C 200');

  assert.deepEqual(result, { title: 'Fiche', key: 'C 200', fields: [] });
  assert.equal(api.jsonCalls.length, 1);
  assert.equal(api.jsonCalls[0].path, '/api/views/detail?key=C%20200');
  assert.deepEqual(api.jsonCalls[0].opts, { yaml: 'title: Stock\n', decimals: true });
});

test('createViews exposes its scope — the honest-empty message builds from it', () => {
  const views = createViews({ json: () => {}, text: () => {} }, 'stock');
  assert.equal(views.scope, 'stock');
});

test('render(): page option → pageSize and cursor ride after the filters, the cursor encoded', async () => {
  const api = fakeApi({ rows: [] });
  const views = createViews(api, 'stock');

  await views.render('title: Stock\n', ['montant>1000'], { pageSize: 50, cursor: 'a-b_c' });
  assert.equal(api.jsonCalls[0].path, '/api/views/render?filter=montant%3E1000&pageSize=50&cursor=a-b_c');

  await views.render('title: Stock\n', [], { pageSize: 50 });
  assert.equal(api.jsonCalls[1].path, '/api/views/render?pageSize=50');

  await views.render('title: Stock\n', [], { pageSize: 50, cursor: 'x y&z' });
  assert.equal(api.jsonCalls[2].path, '/api/views/render?pageSize=50&cursor=x%20y%26z');
});

test('render(): a null cursor is not sent (first page)', async () => {
  const api = fakeApi({ rows: [] });
  await createViews(api, 'stock').render('title: Stock\n', [], { pageSize: 50, cursor: null });
  assert.equal(api.jsonCalls[0].path, '/api/views/render?pageSize=50');
});

// #2708: a record sheet shows the last record tapped. Each read is answered by hand, in the order the test wants.
function sheet() {
  const states = [];
  const reads = {};
  const opener = createDetailOpener({
    read: (key) => new Promise((resolve, reject) => { reads[key] = { resolve, reject }; }),
    onState: (s) => states.push(s),
  });
  return { opener, reads, last: () => states[states.length - 1] };
}
const record = (key) => ({ key, fields: [] });
const landed = () => new Promise((r) => setImmediate(r));

test('A then B tapped, B answers first: the sheet stays on B', async () => {
  const s = sheet();
  s.opener.open('A'); s.opener.open('B');
  s.reads.B.resolve(record('B')); await landed();
  s.reads.A.resolve(record('A')); await landed();
  assert.equal(s.last().status, 'ready');
  assert.equal(s.last().payload.key, 'B');
});

test('a late failure of A does not replace B either', async () => {
  const s = sheet();
  s.opener.open('A'); s.opener.open('B');
  s.reads.B.resolve(record('B')); await landed();
  s.reads.A.reject(new Error('trop tard')); await landed();
  assert.equal(s.last().payload.key, 'B');
});

test('an answer landing once the sheet is closed does not reopen it', async () => {
  const s = sheet();
  s.opener.open('A');
  s.opener.close();
  s.reads.A.resolve(record('A')); await landed();
  assert.equal(s.last(), null);
});

test('a read that fails says so, with its kind', async () => {
  const s = sheet();
  s.opener.open('A');
  s.reads.A.reject(Object.assign(new Error('scope not granted'), { kind: 'scope' })); await landed();
  assert.deepEqual(s.last(), { status: 'error', kind: 'scope', message: 'scope not granted' });
});

test('the record writes its numbers by the kinds of the view\'s columns (#2885)', async () => {
  const states = [];
  const opener = createDetailOpener({
    read: async (key) => ({ key, fields: [{ name: 'sku', value: key }, { name: 'price', value: '3.333', unit: 'EUR' }] }),
    columns: () => [{ name: 'sku', kind: 'text' }, { name: 'price', kind: 'number', unit: 'EUR' }],
    onState: (s) => states.push(s),
  });
  await opener.open('A');
  assert.equal(states.at(-1).payload.fields[1].value, '3,333');
});
