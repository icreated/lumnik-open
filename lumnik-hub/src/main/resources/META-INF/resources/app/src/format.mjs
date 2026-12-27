// Display formatting for the real PWA at /app/ — ported verbatim from the spike's since()
// (m/index.html, ~L474), with `now` injected so tests can pin it instead of racing Date.now().

import { DOOR_CONFLICTS } from './door-tokens.mjs';
import { exactFigure, isExact } from './exact.mjs';
import { dateFormat, numberFormat } from './locale.mjs';

export function since(iso, now = Date.now()) {
  const s = (now - Date.parse(iso)) / 1000;
  if (s < 3600) return `il y a ${Math.max(1, Math.round(s / 60))} min`;
  if (s < 86400) return `il y a ${Math.round(s / 3600)} h`;
  return `il y a ${Math.round(s / 86400)} j`;
}

// "3 déc. à 07:00": in `zone` when given — a deadline is local to its expectation — else in the reader's own; null when
// the date is absent or unreadable.
export function when(iso, zone) {
  const t = new Date(iso);
  if (!iso || Number.isNaN(t.getTime())) return null;
  try {
    return dayAndTime(t, zone);
  } catch {
    // a zone the hub reads and this browser does not (UTC+02:00): the date in UTC, and said so
    return `${dayAndTime(t, 'UTC')} UTC`;
  }
}

function dayAndTime(t, timeZone) {
  const day = dateFormat({ day: 'numeric', month: 'short', timeZone }).format(t);
  const time = dateFormat({ hour: '2-digit', minute: '2-digit', timeZone }).format(t);
  return `${day} à ${time}`;
}

// missing values render as an honest em dash, not a blank — 0/'' are present values and pass through
export function cell(v) {
  return v === null || v === undefined ? '—' : String(v);
}

// ── a figure the tenant's display converts (#2524) ─────────────────────────────────────────────────────
// The hub converts (#2523): a `{values, units}` block beside a row — a search hit's `display`, an Entity row's or a
// view row's `_display` — holds each figure it moves and the unit shown. The app shows that figure, in the locale, and
// the value as stored, with its unit, in the title (settled with Sergey on 2026-12-16).

/** A figure the hub converted, in the tenant's locale: the hub rounded it, nothing is cut here. */
export function figure(n) {
  return isExact(n) ? exactFigure(n, numberFormat()) : numberFormat({ maximumFractionDigits: 20 }).format(n);
}

/** What `display` moves of `name`: `{value, unit}`, the figure converted and the unit shown; null when it moves none. */
export function moved(display, name) {
  if (!display || !display.values || !display.units) return null;
  const value = display.values[name];
  const unit = display.units[name];
  return (Number.isFinite(value) || isExact(value)) && typeof unit === 'string' && unit !== ''
    ? { value, unit } : null;
}

/** The unit a value is stored in: as written, or `{column}` read from the row's own column; null when none (#2509). */
export function rowUnit(written, row) {
  if (typeof written !== 'string' || written.trim() === '') return null;
  const perRow = /^\{([^{}\s]+)\}$/.exec(written);
  if (!perRow) return written;
  const read = row && row[perRow[1]];
  return typeof read === 'string' && read.trim() !== '' ? read.trim() : null;
}

/** A value as stored, with its unit; a missing value is an em dash, and no unit. */
export function withUnit(value, unit) {
  return cell(value) + (unit && value !== null && value !== undefined ? ` ${unit}` : '');
}

/** What a converted figure's title says: the value as stored, written as `stored` says it. */
export function storedTitle(stored) {
  return `stocké : ${stored}`;
}

/** A value as the app shows it, `{text, title}`: converted when `shown` moves it, the stored one in its title; else as stored. */
export function shownCell(value, unit, shown) {
  if (shown) return { text: `${figure(shown.value)} ${shown.unit}`, title: storedTitle(withUnit(value, unit)) };
  return { text: withUnit(value, unit), title: null };
}

// A ledger value of null is an absent value (a lookup row with nothing to say), distinct from the
// real empty string — never a blank that could pass for one.
export function ledgerValue(v) {
  return v === null || v === undefined ? '(empty)' : String(v);
}

// #874 — the fused records an answer filtered on while their sources disagree, in business French.
// Pure, so the wording is tested here and the component only lays it out.
export function disputedBlock(disputed, truncated) {
  if (!disputed || disputed.length === 0) return null;
  const items = disputed.map(d => {
    const name = `${d.key} · ${d.label || d.column}`;
    const head = d.counted
      ? `${name} — comptée avec « ${d.matched} »`
      : `${name} — écartée, alors qu'une source indique « ${d.matched} »`;
    const sources = (d.sources || []).map(s => `${s.src} : ${ledgerValue(s.value)}`).join(' · ');
    return { head, sources };
  });
  return { title: '⚡ Désaccord sur une valeur filtrée', items, more: truncated ? "… et d'autres fiches" : null };
}

// The doors an abstention names, as THIS surface's gesture — null when it has none, and a token
// this build does not know maps to null too, so it is passed over rather than rendered raw (#515).
//
// The wording is what the button DOES: it opens the fiches. The disagreements are shown on each
// fiche's own detail, one tap further, so "voir les désaccords" would promise a screen this
// button does not reach. `lifecycle` gets nothing at all — the PWA has no lifecycle surface, and
// the sentence in `answer` has already told the business user the declaration exists.
export function doorGesture(door) {
  if (door === DOOR_CONFLICTS) return 'Ouvrir les fiches — les désaccords sont sur chaque fiche';
  return null;
}

// P6 — the freshness dial, in business words. Absent input -> null: the surface stays
// silent rather than showing a fabricated age (the server already states absence by
// omitting dataAsOf when the scope has no completed run).
export function dataAsOfLabel(iso, now = Date.now()) {
  if (!iso) return null;
  return `données : ${since(iso, now)}`;
}

// #2400: the label of a hub answer's dataAsOf, followed by the source holding it when the hub names that source to
// this caller (dataAsOfHeldBy); the label alone otherwise, and nothing without a date.
export function dataAsOfLine(answer, now = Date.now()) {
  const label = dataAsOfLabel(answer && answer.dataAsOf, now);
  return label && withHeldBy(label, answer.dataAsOfHeldBy);
}

// `text` followed by the source holding its date, when one is named; `text` as is otherwise.
export function withHeldBy(text, heldBy) {
  const held = heldByText(heldBy);
  return held ? `${text} (source la plus ancienne : ${held})` : text;
}

// The source holding a date as the hub names it (#2400): connector/endpoint, a connector alone, or a joined metric;
// null for anything else — the hub names a source with non-empty text only.
export function heldByText(heldBy) {
  if (!heldBy || typeof heldBy !== 'object') return null;
  const named = (v) => typeof v === 'string' && v !== '';
  if (named(heldBy.connector)) return named(heldBy.endpoint) ? `${heldBy.connector}/${heldBy.endpoint}` : heldBy.connector;
  return named(heldBy.metric) ? `métrique ${heldBy.metric}` : null;
}

// #879: the body of an analytic ask. This shell is French only, so it names its answer language —
// a terse question ("SO-000004 statut ?") carries none, and the model would fall back to English.
// #1097: `previous` is the sentence a follow-up continues (thread.mjs previousOf), absent for a standalone question.
export function analyticAsk(question, scope, previous) {
  return { question, mode: 'analytic', scope, lang: 'fr', ...(previous ? { previous } : {}) };
}
