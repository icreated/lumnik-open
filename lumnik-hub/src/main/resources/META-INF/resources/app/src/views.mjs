// View discovery + rendering for the real PWA at /app/ — ported from the spike's
// discoverView()/renderViews()/openDetail() (m/index.html, ~L388-L459).
// B5: filters are passed through raw, one `filter=` query param per string, encoded — no
// client-side validation. The hub is the one honest referee for what a filter means; this
// module never second-guesses it.

import { plain } from './exact.mjs';
import { cellKind, figure, moved, rowUnit, shownCell, storedFigure, storedTitle, withUnit } from './format.mjs';

// A double is a number JavaScript holds as Java does: read as one, it loses the zero Java adds, 77.0, in a cell, a key and a
// link. A numeric keeps the text the hub wrote (#2885).
const isDouble = (column) => /^(double precision|real|float[48])$/i.test(column.pgType);
const asDouble = (v) => (typeof v === 'string' && Number.isFinite(Number(v)) && v.trim() !== '' ? Number(v) : v);

export function createViews(api, scope) {
  function list() {
    return api.json(`/api/views?scope=${encodeURIComponent(scope)}`, { method: 'GET' });
  }

  function yaml(name) {
    return api.text(`/api/views/${encodeURIComponent(name)}`, 'application/yaml');
  }

  // `page` ({pageSize, cursor}) opts into the hub's paged read; the cursor is opaque and sent back
  // exactly as issued. Without it the hub answers its unpaged, capped read.
  async function render(yaml, filters = [], { pageSize, cursor } = {}) {
    const parts = filters.map(f => 'filter=' + encodeURIComponent(f));
    if (pageSize != null) parts.push('pageSize=' + encodeURIComponent(pageSize));
    if (cursor != null) parts.push('cursor=' + encodeURIComponent(cursor));
    const qs = parts.length ? '?' + parts.join('&') : '';
    const result = await api.json('/api/views/render' + qs, { yaml, decimals: true });
    for (const c of (result.columns || []).filter(isDouble)) for (const row of result.rows) row[c.name] = asDouble(row[c.name]);
    return result;
  }

  function detail(yaml, key) {
    return api.json(`/api/views/detail?key=${encodeURIComponent(key)}`, { yaml, decimals: true });
  }

  return { list, yaml, render, detail, scope };
}

/**
 * #2524: a view's cell as the app shows it, `{text, title}`: the figure the tenant's display moves in its row's
 * `_display`, the value as stored in the title; else the value as stored with the column's unit — its row's when read
 * per row (#2523), a number in the locale when `kind` says it is one (#2885).
 */
export function viewCell(row, column, kind = column.kind) {
  return shownCell(row[column.name], rowUnit(column.unit, row), moved(row._display, column.name), kind);
}

/**
 * #2524: one record of a view as the app shows it: each field the display moves converted, the stored one in its title.
 * `columns`, the view's, say which of the other fields are numbers (#2885).
 */
export function shownDetail(payload, columns = []) {
  const kinds = new Map(columns.map((c) => [c.name, cellKind(columns, c)]));
  const doubles = new Set(columns.filter(isDouble).map((c) => c.name));
  return {
    ...payload,
    fields: (payload.fields || []).map((written) => {
      const f = doubles.has(written.name) ? { ...written, value: asDouble(written.value) } : written;
      const shown = f.display ? moved({ values: { v: f.display.value }, units: { v: f.display.unit } }, 'v') : null;
      const { display, ...field } = f;
      return shown
        ? { ...field, value: figure(shown.value), unit: shown.unit, title: storedTitle(withUnit(plain(String(f.value)), f.unit)) }
        : { ...field, ...storedFigure(f.value, f.unit, kinds.get(f.name)) };
    }),
  };
}

/**
 * One record's sheet, apart from the screen (#2708): the last record tapped wins, and an answer landing once the sheet is
 * closed never reopens it.
 *   read(key) → Promise<payload>   columns() → the view's   onState(null | {status, payload? | kind?, message?})
 */
export function createDetailOpener({ read, columns = () => [], onState }) {
  let seq = 0;

  async function open(key) {
    const mine = ++seq;
    onState({ status: 'loading' });
    let next;
    try {
      next = { status: 'ready', payload: shownDetail(await read(key), columns()) };   // #2524
    } catch (e) {
      next = { status: 'error', kind: (e && e.kind) || 'error', message: (e && e.message) || String(e) };
    }
    if (mine === seq) onState(next);
  }

  function close() { seq += 1; onState(null); }

  return { open, close };
}

/**
 * #2533 review: the title a card or a map point shows — its row's second column as its cell reads, converted when the
 * display moves it; its key, as stored, when it has none. The key itself is never converted.
 */
export function titleCell(row, columns) {
  const second = columns[1];
  if (!second || row[second.name] === null || row[second.name] === undefined) {
    return { text: String(row[columns[0].name] ?? ''), title: null };
  }
  return viewCell(row, second);
}
