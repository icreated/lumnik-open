// The Metrics tab's logic (#2191): which metrics the app shows, the query that opens one class of one
// partition, and every word and bar of a distribution. Pure, so the decisions are tested here and the
// component only lays them out. The hub serves every figure: nothing here sums or rebuilds a distribution.

import { cell } from './format.mjs';

/** Past this many partitions, a select replaces the chips. */
export const MAX_CHIPS = 12;

const PERCENT = new Intl.NumberFormat('fr-FR', { maximumFractionDigits: 1 });
const COUNT = new Intl.NumberFormat('fr-FR');
// The ISO 4217 codes the runtime knows (none where Intl.supportedValuesOf is missing: amounts print as before)
const CURRENCIES = new Set(typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('currency') : []);
const AMOUNTS = new Map();   // one formatter per currency met

/**
 * A measure's number. In a currency, at least that currency's decimals (#2199: "315 383,70 EUR", "1 200 JPY"), and
 * never fewer digits than any other number: an average price of 1,859 EUR stays 1,859.
 */
export function amount(n, unit) {
  if (!CURRENCIES.has(unit)) return COUNT.format(n);
  if (!AMOUNTS.has(unit)) {
    const digits = new Intl.NumberFormat('fr-FR', { style: 'currency', currency: unit }).resolvedOptions().minimumFractionDigits;
    const most = COUNT.resolvedOptions().maximumFractionDigits;
    AMOUNTS.set(unit, new Intl.NumberFormat('fr-FR', { minimumFractionDigits: digits, maximumFractionDigits: Math.max(digits, most) }));
  }
  return AMOUNTS.get(unit).format(n);
}

/** A measure as the app writes it: its number and its unit, "—" when it has none (the Métriques card, a decision's detail). */
export function measure(n, unit) {
  if (!Number.isFinite(n)) return '—';
  return unit ? `${amount(n, unit)} ${unit}` : COUNT.format(n);
}

/** The app scope's metrics that have a cut, in the hub's order; an invalid one is kept, the screen greys it. */
export function scopeMetrics(summaries, scope) {
  return (summaries || []).filter((m) => m.scope === scope && Array.isArray(m.cuts) && m.cuts.length > 0);
}

/** The tab is worth showing when the app's scope has a valid metric with a cut. */
export async function probeMetrics(api, scope) {
  const list = await api.json('/api/metrics', { method: 'GET' });
  return scopeMetrics(list, scope).some((m) => m.status === 'valid');
}

/**
 * The query string that opens `label` of the cut `entry` in one partition: each key sent back as the hub's
 * own text (`selector`), never its displayed value; a null key as `withinNull`.
 */
export function classQuery({ entry, label, selector }) {
  const parts = [`class=${encodeURIComponent(`${entry}:${label}`)}`];
  for (const [key, value] of Object.entries(selector || {})) {
    parts.push(value === null ? `withinNull=${encodeURIComponent(key)}`
      : `within.${encodeURIComponent(key)}=${encodeURIComponent(value)}`);
  }
  return parts.join('&');
}

function number(v) {
  if (v === null || v === undefined || v === '') return NaN;
  return typeof v === 'number' ? v : Number(v);
}

/** A bar's style for a share in [0, 100]; none outside, where a clamped bar would lie and the number alone is true. */
export function bar(share) {
  const n = number(share);
  return Number.isFinite(n) && n >= 0 && n <= 100 ? { width: `${n}%` } : null;
}

/** A share in percentage points, one decimal, a French comma; a dash when there is none. */
export function shareText(share) {
  const n = number(share);
  return Number.isFinite(n) ? `${PERCENT.format(n)} %` : '—';
}

/** One class as a sentence with no noun: its size, its share of the groups, its share of the value. */
export function classSentence(c) {
  return `${COUNT.format(c.count)} · ${shareText(c.countShare)} du nombre → ${shareText(c.share)} de la valeur`;
}

/** How many of an open class are shown, when the hub cut its rows; null otherwise. */
export function capSentence(shown, count) {
  return shown < count ? `${COUNT.format(shown)} premiers sur ${COUNT.format(count)}` : null;
}

/** A partition's name on its chip: its keys' values joined, null as a dash, the empty string named. */
export function partitionLabel(within) {
  return Object.values(within || {})
    .map((v) => (v === null || v === undefined ? '—' : v === '' ? '(vide)' : String(v)))
    .join(' · ');
}

/**
 * One group of an open class: its keys (every column that is no measure, no across column, not
 * `_disputed`, nor one of the partition keys `omit` its chip already says), then each measure with its
 * unit. With more than one measure each value says its measure's name (#2195: "48 lots · 2 400 lots"
 * read as nothing), the one the cut reads (`first`) leading. `columns` are the hub's, in view order.
 */
export function groupLine(row, columns, definition, omit = [], first = null) {
  const measures = [...((definition && definition.measures) || [])]
    .sort((a, b) => (b.column === first) - (a.column === first));
  const across = new Set(((definition && definition.across) || []).flatMap((a) => (a.columns || []).map((c) => c.column)));
  const measured = new Set(measures.map((m) => m.column));
  const keys = columns.filter((c) => c !== '_disputed' && !measured.has(c) && !across.has(c) && !omit.includes(c))
    .map((c) => cell(row[c]));
  const named = measures.length > 1;
  const values = measures.map((m) => {
    const n = number(row[m.column]);
    const text = measure(n, m.unit);
    // one piece: name, number and unit held together by no-break spaces, so a value never wraps inside
    return (named ? `${m.column} ${text}` : text).replace(/ /g, '\u00a0');
  });
  return { keys: keys.join(' · '), values };
}

/** The groups a cut leaves out of its population, counted. */
export function unclassifiedText(n) {
  return `${COUNT.format(n)} non classé${n > 1 ? 's' : ''}`;
}
