// The Metrics tab's logic (#2191): which metrics the app shows, the query that opens one class of one
// partition, and every word and bar of a distribution. Pure, so the decisions are tested here and the
// component only lays them out. The hub serves every figure: nothing here sums or rebuilds a distribution.

import { exactFigure, isExact } from './exact.mjs';
import { cell, figure, moved, storedTitle } from './format.mjs';
import { dateFormat, numberFormat } from './locale.mjs';

/** Past this many partitions, a select replaces the chips. */
export const MAX_CHIPS = 12;

// In the tenant's locale (#2524): a share with its percent sign as the locale writes it, a count, and a series
// statistic with no unit (a cv) to the 4 decimals the hub classes it at (#2249)
const PERCENT = () => numberFormat({ style: 'unit', unit: 'percent', maximumFractionDigits: 1 });
const COUNT = () => numberFormat();
// The ISO 4217 codes the runtime knows (none where Intl.supportedValuesOf is missing: amounts print as before)
const CURRENCIES = new Set(typeof Intl.supportedValuesOf === 'function' ? Intl.supportedValuesOf('currency') : []);

// #2865: at most 2 decimals for a share in %, 4 for anything else, as lm writes a decision's figures; under three
// significant digits that way, a small figure keeps three: 0,00025 mg/L read as 0, then as 0,0003, would be another one
function cut(n, unit) {
  const most = unit === '%' ? 2 : 4;
  return n !== 0 && Math.abs(n) < 10 ** (2 - most) ? { maximumSignificantDigits: 3 } : { maximumFractionDigits: most };
}

/** The number `n` reads as once cut for `unit`: what a caller compares before it shows the cut. */
export function cutTo(n, unit) {
  return Number(new Intl.NumberFormat('en-US', { useGrouping: false, ...cut(n, unit) }).format(n));
}

/**
 * A measure's number. In a currency, at least that currency's decimals (#2199: "315 383,70 EUR", "1 200 JPY"), and
 * never fewer digits than any other number: an average price of 1,859 EUR stays 1,859. `whole` cuts nothing.
 */
export function amount(n, unit, whole = false) {
  if (whole) return figure(n);
  const digits = CURRENCIES.has(unit)
    ? numberFormat({ style: 'currency', currency: unit }).resolvedOptions().minimumFractionDigits : 0;
  if (isExact(n)) return exactFigure(n, COUNT(), digits);
  const shown = cut(n, unit);
  return numberFormat(shown.maximumSignificantDigits ? shown
    : { minimumFractionDigits: digits, maximumFractionDigits: Math.max(digits, shown.maximumFractionDigits) }).format(n);
}

/** A measure as the app writes it: its number and its unit, "—" when it has none (the Métriques card, a decision's detail). */
export function measure(n, unit, whole = false) {
  if (!Number.isFinite(n) && !isExact(n)) return '—';
  return unit ? `${amount(n, unit, whole)} ${unit}` : amount(n, unit, whole);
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
 * own text (`selector`), never its displayed value; a null key as `withinNull`. A null `label` opens the
 * groups the cut leaves out, by their own parameter (#2249).
 */
export function classQuery({ entry, label, selector }) {
  const parts = [label === null ? `unclassified=${encodeURIComponent(entry)}`
    : `class=${encodeURIComponent(`${entry}:${label}`)}`];
  for (const [key, value] of Object.entries(selector || {})) {
    parts.push(value === null ? `withinNull=${encodeURIComponent(key)}`
      : `within.${encodeURIComponent(key)}=${encodeURIComponent(value)}`);
  }
  return parts.join('&');
}

/** `v` as a number, NaN for none; one past what JavaScript holds stays its text, for measure. */
function number(v) {
  if (v === null || v === undefined || v === '') return NaN;
  if (isExact(v)) return v;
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
  return Number.isFinite(n) ? PERCENT().format(n) : '—';
}

/** One class as a sentence with no noun: its size, its share of the groups, its share of the value. */
export function classSentence(c) {
  return `${COUNT().format(c.count)} · ${shareText(c.countShare)} du nombre → ${shareText(c.share)} de la valeur`;
}

/** How many of an open class are shown, when the hub cut its rows; null otherwise. */
export function capSentence(shown, count) {
  return shown < count ? `${COUNT().format(shown)} premiers sur ${COUNT().format(count)}` : null;
}

/** Where the partition of `selector` stands in `parts`, read again since (#2865); -1 when it is gone. */
export function sameSelector(parts, selector) {
  const wanted = JSON.stringify(selector || {});
  return parts.findIndex((p) => JSON.stringify(p.selector || {}) === wanted);
}

/**
 * Where the partition and the cut on screen, `before[partition]` and its cut `cut`, stand in `after`, read again since
 * (#2865): each found by its name, the first in the place of one that is gone; `kept` when both are still there.
 */
export function samePlace(before, after, { partition, cut }) {
  const was = before[partition];
  const at = was ? sameSelector(after, was.selector) : -1;
  const now = after[Math.max(at, 0)];
  const c = was && now && was.cuts[cut] ? now.cuts.findIndex((k) => k.entry === was.cuts[cut].entry) : -1;
  return { partition: Math.max(at, 0), cut: Math.max(c, 0), kept: at >= 0 && c >= 0 };
}

/** A partition's name on its chip: its keys' values joined, null as a dash, the empty string named. */
export function partitionLabel(within) {
  return Object.values(within || {})
    .map((v) => (v === null || v === undefined ? '—' : v === '' ? '(vide)' : String(v)))
    .join(' · ');
}

/**
 * One group of an open class: its keys (every column that is no measure, no across or over_time column,
 * not `_disputed`, nor one of the partition keys `omit` its chip already says), then each measure with its
 * unit, then each over_time class (#2249) and statistic (#2248). With more than one value each says its column's name
 * (#2195: "48 lots · 2 400 lots" read as nothing), the measure the cut reads (`first`) leading. `columns`
 * are the hub's, in view order. #2524: `display`, the `{values, units}` the hub converted of this row: a value it moves
 * reads converted, and `titles` holds, beside each value, the value as stored (null for one it does not move).
 */
export function groupLine(row, columns, definition, omit = [], first = null, display = null) {
  const measures = [...((definition && definition.measures) || [])]
    .sort((a, b) => (b.column === first) - (a.column === first));
  const across = new Set(((definition && definition.across) || []).flatMap((a) => (a.columns || []).map((c) => c.column)));
  const series = ((definition && definition.overTime) || []).flatMap((e) => e.columns || []);
  const overTime = new Set(series.map((c) => c.column));
  // a periods column, of any role, is never a key (#2304): its sides and formulas are values the app does not line up here
  const periods = new Set(((definition && definition.periods) || []).flatMap((e) => (e.columns || []).map((c) => c.column)));
  const measured = new Set(measures.map((m) => m.column));
  const keys = columns.filter((c) => c !== '_disputed' && !measured.has(c) && !across.has(c) && !overTime.has(c)
    && !periods.has(c) && !omit.includes(c)).map((c) => cell(row[c]));
  // a class reads with its numbers (#2249): the letter, then the statistics; an empty class says so, and why, with
  // the columns its preset marks as explaining it — this reader never knows which they are
  const shown = [...measures];
  for (const e of (definition && definition.overTime) || []) {
    for (const c of e.columns || []) {
      if (c.role === 'statistic') shown.push(c);
      if (c.role !== 'class') continue;
      shown.push(c);
      if (row[c.column] == null) {
        shown.push(...(e.columns || []).filter((p) => p.explainsUnclassified === true));
      }
    }
  }
  // one value per column, where it first comes: a marked statistic reads beside the empty class it explains, and a
  // mark on any column already shown never shows it twice
  const once = shown.filter((m, i) => shown.findIndex((o) => o.column === m.column) === i);
  const named = once.length > 1;
  const titles = [];
  const values = once.map((m) => {
    const n = number(row[m.column]);
    const shownAs = m.role === 'class' ? null : moved(display, m.column);
    const stored = m.role === 'class'
      ? (row[m.column] == null ? 'non classé' : cell(row[m.column]))
      : measure(n, m.unit);
    const text = shownAs ? `${figure(shownAs.value)} ${shownAs.unit}` : stored;
    titles.push(shownAs ? storedTitle(stored) : null);
    // one piece: name, number and unit held together by no-break spaces, so a value never wraps inside
    return (named ? `${m.column} ${text}` : text).replace(/ /g, '\u00a0');
  });
  return display ? { keys: keys.join(' · '), values, titles } : { keys: keys.join(' · '), values };
}

// An over_time period's unit in French: the singular, and the plural with its agreement (#2248)
const PERIODS = {
  day: ['le jour complet', 'jours complets'],
  week: ['la semaine complète', 'semaines complètes'],
  month: ['le mois complet', 'mois complets'],
  year: ['l\u2019année complète', 'années complètes'],
};

// A season's months in French (#2333): « de mars à août », « d’avril », one month alone
const MONTHS = ['janvier', 'février', 'mars', 'avril', 'mai', 'juin', 'juillet', 'août', 'septembre', 'octobre',
  'novembre', 'décembre'];

function seasonWords(season) {
  if (!season) return '';
  const from = MONTHS[season.from - 1];
  const of = /^[aeiouéâ]/.test(from) ? `d\u2019${from}` : `de ${from}`;
  return season.from === season.to ? ` ${of}` : ` ${of} à ${MONTHS[season.to - 1]}`;
}

/**
 * Each over_time entry's window, one sentence each (#2248), then each periods entry's (#2304, from the first row): how many complete periods before the
 * sources' coverage, the coverage read as a day in the entity's zone; none yet when there is none; a periods entry covered with no row, no group to read.
 */
export function windowSentence(definition, coverageAsOf, firstRow) {
  const series = ((definition && definition.overTime) || []).map((e) => {
    const period = e.period || {};
    const [one, many] = PERIODS[period.unit] || [period.unit, period.unit];
    const window = (e.horizon === 1 ? one : `${e.horizon} ${many}`) + seasonWords(e.season);
    if (!coverageAsOf) return `${e.entry} : ${window} avant la couverture, aucune encore`;
    const day = dateFormat({ dateStyle: 'short', timeZone: period.zone || 'UTC' }).format(new Date(coverageAsOf));
    return `${e.entry} : ${window} avant la couverture du ${day}`;
  });
  return [...series, ...periodsSentences(definition, coverageAsOf, firstRow)];
}

// each periods entry's two windows, read from the result's first row, bounds as [start, end) (#2304); covered with no
// row, the windows exist but no group holds them
function periodsSentences(definition, coverageAsOf, row) {
  return ((definition && definition.periods) || []).map((e) => {
    if (coverageAsOf && !row) return `${e.entry} : aucun groupe à lire`;
    const at = (s) => row && row[`${e.entry}_${s}`];
    const [cs, ce, ps, pe, n] = ['current_start', 'current_end', 'previous_start', 'previous_end', 'days'].map(at);
    if ([cs, ce, ps, pe, n].some((v) => v === undefined || v === null || v === '')) return `${e.entry} : aucune fenêtre encore`;
    return `${e.entry} : en cours [${cs}, ${ce}), précédente [${ps}, ${pe}), ${Number(n) === 1 ? '1 jour complet' : `${n} jours complets`}`;
  });
}

/** The groups a cut leaves out of its population, counted. */
export function unclassifiedText(n) {
  return `${COUNT().format(n)} non classé${n > 1 ? 's' : ''}`;
}
