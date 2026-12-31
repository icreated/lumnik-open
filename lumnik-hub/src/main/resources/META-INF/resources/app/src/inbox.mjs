// The Décisions tab's reads: the open app's decisions (#2220), for its list and its badge alike, and one decision's
// detail (#2222). The hub narrows to the scope; this client never widens.
import { isExact } from './exact.mjs';
import { amount, cutTo, measure } from './metrics.mjs';
import { cell, when, withHeldBy } from './format.mjs';
import { dateFormat, numberFormat } from './locale.mjs';
import { WORDS } from './filters.mjs';

/** The most the door gives at once. */
const DOOR_LIMIT = 200;
const TREATED_SHOWN = 50;

const listUrl = (scope, all) => `/api/inbox?limit=${DOOR_LIMIT}${all}&scope=${encodeURIComponent(scope)}`;

/**
 * The decisions that wait, newest first, and whether more may wait than the door gives at once: read on their own, so
 * no number of treated ones hides an older one (#2703).
 */
export async function listOpen(api, scope) {
  const entries = await api.json(listUrl(scope, ''), { method: 'GET' });
  return { entries, more: entries.length >= DOOR_LIMIT };
}

/** What the tab shows, as listOpen gives it: every decision that waits, then the last treated ones. */
export async function listInbox(api, scope) {
  const [open, recent] = await Promise.all([listOpen(api, scope), api.json(listUrl(scope, '&all=true'), { method: 'GET' })]);
  const treated = recent.filter((e) => e.acked).slice(0, TREATED_SHOWN);
  const ids = new Set(treated.map((e) => e.id)); // treated between the two reads: in both, and treated it is
  return { entries: [...open.entries.filter((e) => !ids.has(e.id)), ...treated], more: open.more };
}

const withoutRefusal = ({ refusal, ...e }) => e;

/**
 * The list with why decision `id` could not be treated, on its own card (#2708); `said` null clears it: a new try. One
 * treated already stays so: of two tries, one may fail after the other passed.
 */
export function refuseTreat(list, id, said) {
  return { ...list, entries: list.entries.map((e) => (e.id === id && !e.acked ? { ...e, refusal: said } : e)) };
}

/**
 * The list once decision `id` is treated: its card stays where it is. Moved, the next card's button would come under the
 * finger that just pressed, and a second press would treat a decision nobody read.
 */
export function treat(list, id) {
  return { ...list, entries: list.entries.map((e) => (e.id === id ? { ...withoutRefusal(e), acked: true } : e)) };
}

/** What the badge says: the decisions not yet treated, « 200+ » when more may wait — never a number too small. */
export function openCount({ entries, more }) {
  const n = entries.filter((e) => !e.acked).length;
  return more ? `${n}+` : n;
}

/**
 * The Décisions tab's list, apart from its screen (#2708): a tab switch unmounts the screen while a « Traiter » is on its
 * way, and its answer is for the screen come back to, and for the badge, whichever tab is shown.
 *   onList({entries, more})   onError(e): the list did not come   onBadge(count)   onNews(n): decisions not on screen
 */
export function createDesk() {
  let known = null; // the last list the screen read, as the hub gave it
  let waiting = null; // the one asked for last, by the screen or in the background (#2865): the badge counts it
  let asked = 0; // each read of what waits takes the next number: two may cross
  let landed = 0; // the number of `waiting`: an answer asked for before it is out of date
  let knownScope = null;
  let screen = null; // the one mounted; `read` once its own list has landed
  let onBadge = null;
  const treated = new Set(); // their 200 is final: a list read before it and landing after does not reopen them
  const refused = new Map(); // id -> why its last « Traiter » failed, until a screen has said it and is left
  const said = new Set(); // the ids of those a screen has said

  function marked(list) {
    const withWhy = [...refused].reduce((l, [id, why]) => refuseTreat(l, id, why), list);
    return [...treated].reduce((l, id) => treat(l, id), withWhy);
  }

  function tell() {
    if (!known) return;
    const list = marked(known);
    if (screen && screen.read) {
      screen.onList(list);
      for (const id of refused.keys()) said.add(id);
    }
    onBadge(openCount(marked(waiting)));
  }

  /** Keeps `list`, asked for as number `turn`, as what waits; false when one asked for later is here already. */
  function newest(turn, list) {
    if (turn < landed) return false;
    landed = turn;
    waiting = list;
    return true;
  }

  /** Tells the screen how many decisions wait that it does not show. */
  function tellNews() {
    if (!known || !screen || !screen.read) return;
    // later than any shown: past 200 open, one treated lets an older one into the list, which is no news
    const last = Math.max(0, ...known.entries.map((e) => e.id));
    screen.onNews(waiting.entries.filter((e) => e.id > last).length);
  }

  /** Reads the list for a screen just mounted; returns what it calls when it leaves. */
  function open(next) {
    const mine = { onList: next.onList, onNews: next.onNews, read: false };
    screen = mine;
    onBadge = next.onBadge;
    for (const id of said) refused.delete(id);
    said.clear();
    if (next.scope !== knownScope) { known = null; waiting = null; knownScope = next.scope; }
    const turn = ++asked;
    listInbox(next.api, next.scope).then((list) => {
      if (screen !== mine) return;
      known = list;
      newest(turn, list);
      mine.read = true;
      tellNews();
      tell();
    }, (e) => { if (screen === mine) next.onError(e); });
    return () => { if (screen === mine) screen = null; };
  }

  /**
   * What waits, read in the background (#2865): the badge counts it, and the screen hears how many decisions it does not
   * show. Its cards stay as they are: one added above would put another decision's button under the finger (#2708).
   */
  async function look(api, scope, badge) {
    const turn = ++asked;
    const list = await listOpen(api, scope);
    if (!newest(turn, list)) return;
    badge(openCount(marked(list)));
    tellNews();
  }

  async function treatIt(api, id) {
    refused.delete(id);
    said.delete(id);
    tell();
    try {
      await api.json(`/api/inbox/${id}/ack`, { json: {} }); // the ack IS an event (C2)
      treated.add(id);
    } catch (e) {
      if (e && e.kind === 'auth') return; // the shell shows the login
      refused.set(id, { kind: (e && e.kind) || 'error', message: (e && e.message) || String(e) });
    }
    tell();
  }

  return { open, treat: treatIt, look };
}

/** The page's one desk: the tab's screen and its start-up count share it. */
export const desk = createDesk();

/** One decision, its evidence and the hub's reading of it, asked within the app's scope. */
export function getDecision(api, id, scope) {
  return api.json(`/api/inbox/${id}?scope=${encodeURIComponent(scope)}`, { method: 'GET' });
}

/**
 * The opened detail once the answer of opening `token` lands: `next` only while that opening is still the one awaited
 * — never a sheet closed meanwhile, another card tapped, an app left, nor an earlier opening of the same decision
 * (A → another app → A, the same id tapped again): an id says which decision, only the token says which opening.
 */
export function settle(opened, token, next) {
  return opened && opened.token === token && opened.status === 'loading' ? next : opened;
}

/** #2223: the model's sentence about one decision, asked in French within the app's scope. */
export function explainDecision(api, id, scope) {
  return api.json(`/api/inbox/${id}/explanation?scope=${encodeURIComponent(scope)}&lang=fr`, { json: {} });
}

/** The door's answer as the sheet shows it: the model's sentence, a refusal (never its text), or nothing to show. */
export function explanationOf(answer) {
  if (isObject(answer) && typeof answer.text === 'string' && answer.text !== '') return { status: 'explained', text: answer.text };
  if (isObject(answer) && typeof answer.refused === 'string') return { status: 'refused' };
  return { status: 'unavailable' };
}

/**
 * The action is offered when the hub has a model to ask (`me`) and says the decision is explainable (#2327): the
 * detail's `explainable` flag is the hub's one rule — an entry's condition, a descent's band — which this never
 * guesses from the evidence. A hub older than the flag sends none: not explainable.
 */
export function offersExplanation(d, explains) {
  return explains === true && d?.explainable === true;
}

/** An explanation's state lands only in the opening that asked for it — the same rule as `settle`, by its token. */
export function settleExplanation(opened, token, explanation) {
  return opened && opened.token === token ? { ...opened, explanation } : opened;
}

const PLAIN = () => numberFormat({ maximumFractionDigits: 20 });   // in the tenant's locale (#2524)

/**
 * A decision's detail in French (#2222, spec §7): labelled sections, every word from the door's answer. The why and the
 * end come from the hub's reading; the result, the group, since when and the disputed count from the evidence, each
 * section on its own — one of an unexpected shape is left out, the others shown.
 */
export function decisionSections(d) {
  const ev = isObject(d && d.evidence) ? d.evidence : {};
  const reading = d && isObject(d.reading) && Array.isArray(d.reading.conditions) ? d.reading : null;
  const workflow = typeof ev.state === 'string' && ev.state !== '';
  return [
    // #2301: a band table's decision — the band reached, where it came from, each line's proof
    ['Palier', () => isObject(d.band) && band(d.band)],
    // #2274: a missed delivery — what was expected, by when, the last file read, the run that looked
    ['Attendu', () => expected(ev.expects)],
    ['Échéance', () => isObject(ev.expects) && line(when(ev.occurrence, ev.expects.zone))],
    // the newest file read at or before the deadline (#2281); none read is said, a date that does not read drops the
    // section rather than claim there is none
    ['Dernier fichier', () => isObject(ev.expects) && lastFile(ev, ev.expects.zone)],
    ['Constaté par', () => isObject(ev.expects) && lookedBy(ev.proof, ev.expects.zone)],
    // #2283: a Workflow's decision — its state, the deadline that passed or since when it has not moved, its fields
    ['État', () => workflow && [ev.state_label ? `${ev.state} — ${ev.state_label}` : ev.state]],
    ['Échéance', () => workflow && deadline(ev)],
    ['Immobile depuis', () => workflow && unmoved(ev)],
    ['Champs', () => workflow && fields(ev.fields)],
    // #2284: the sources feeding its table, as they stood when it was decided — never their state now
    ['Sources', () => workflow && sources(ev.source_health)],
    ['Pourquoi', () => reading && because(reading, ev.margin)],
    ['Résultat', () => result(ev.metric, d.dataAsOfHeldBy)],
    // #2411: a decision on a row — each value it read, its unit and when it was measured; then its data's date
    ['Valeurs lues', () => isObject(ev.row) && rowValues(ev.row.values)],
    ['Données', () => isObject(ev.row) && [asOfLine(ev.row.as_of, d.dataAsOfHeldBy)].filter(Boolean)],
    // #2426: the members of the group that put it there — how many held its lines, then each listed one, its fields
    ['Membres', () => members(ev.members)],
    // #2288: a row of an Entity joining a metric — the result it read, each value with its unit and definition
    ['Métriques jointes', () => joined(ev.metrics)],
    // #2300: the figures composed on the Entity's own columns — each value with its unit and its formula
    ['Chiffres composés', () => composed(ev.formulas)],
    ['Groupe', () => group(ev.subject, ev.metric)],
    ['Depuis', () => since(ev.entered_since)],
    // any: one condition that stops holding is enough
    ['Prendrait fin', () => reading && reading.endsWhen === 'any' && [`si ${reading.conditions.map(end).join(' ou ')}`]],
    ['Contesté', () => disputed(ev.disputed)],
  ].flatMap(([label, build]) => {
    try {
      const lines = build();
      return lines && lines.length ? [{ label, lines }] : [];
    } catch {
      return [];
    }
  });
}

function isObject(v) {
  return v !== null && typeof v === 'object' && !Array.isArray(v);
}

const MEMBERS = { INSIDE: 'dedans', OUTSIDE: 'dehors' };

// the shape lm's bandLines reads: a name and a from, a move of rise or descent, lines a list — else no section
function band(b) {
  if (!filled(b.name) || !filled(b.from) || (b.move !== 'rise' && b.move !== 'descent') || !lineList(b.lines)) {
    return undefined;
  }
  const lines = [`${b.name} — ${b.move === 'descent' ? 'descend' : 'monte'} depuis ${b.from}`, ...bandLines(b.lines)];
  if (b.move === 'descent' && lineList(b.left)) lines.push(`A quitté ${b.from}`, ...bandLines(b.left));
  // a list in the table's order: each band and its state
  if (Array.isArray(b.membership) && b.membership.length) {
    lines.push(b.membership.map((m) => `${m.band} : ${MEMBERS[m.state] ?? '?'}`).join(' · '));
  }
  return lines;
}

function filled(v) {
  return typeof v === 'string' && v !== '';
}

function lineList(lines) {
  return Array.isArray(lines) && lines.every((l) => isObject(l) && filled(l.line));
}

function bandLines(lines) {
  return lines.map((l) => {
    const verdict = l.holds === true ? 'vérifiée' : l.holds === false ? 'non vérifiée' : 'inconnue';
    const seen = lineValues(l.values);
    return `${l.line} : ${verdict}${seen.length ? ` (${seen.join(', ')})` : ''}`;
  });
}

// a line's values, a list in its order — its column, then its {column} operand: jsonb would re-sort an object's keys
function lineValues(values) {
  if (!Array.isArray(values) || !values.every((x) => isObject(x) && filled(x.column))) return [];
  return values.map((x) => `${x.column} ${cell(x.value)}`);
}

// the conditions, then the cited values: one set of the parts said for them all (#2362)
function because(reading, margin) {
  const said = new Set();
  return [...why(reading.conditions, margin, said), ...cited(reading.cited, said)];
}

function why(conditions, margin, said) {
  return conditions.flatMap((c) => {
    let line = `${c.column} ${WORDS[c.operator] ?? c.operator} ${operand(c.operand)} : ${observed(c.value, c.unit, cutHides(c))}`;
    if (isObject(margin) && margin.column === c.column && (Number.isFinite(margin.distance_inside) || isExact(margin.distance_inside))) {
      const side = String(margin.operator).startsWith('<') ? 'en dessous du seuil' : 'au-dessus du seuil';
      line += `, ${amount(margin.distance_inside, c.unit)} ${side}`;
    }
    const definition = unsaid(c, said);
    return definition ? [line, definition] : [line];
  });
}

// #2305: what the message and emit.fields show, each with its value and its definition — a field the message does
// not name is seen nowhere else
function cited(values, said) {
  return (Array.isArray(values) ? values : []).filter(isObject)
    .flatMap((v) => valueLines({ ...v, definition: unsaid(v, said) }));
}

/**
 * #2362: what a value's definition adds to the values above it. The hub hands an unfolded definition's parts beside
 * it, in its order — its own expression, each measure it reads as `name = …`, `over: …` — and a part is said once, by
 * the first value that reads it; the value's own expression is the part another value writes `<column> = <it>`. Each
 * part is compared whole, never cut. Without parts — a decision stored before them, a definition not unfolded — the
 * whole definition, as before. `own`: the key of the value's own expression (#2369).
 */
function unsaid(v, said, own = (part) => `${v.column} = ${part}`) {
  if (!parted(v)) return v.definition;
  return v.parts.filter((part, i) => {
    const key = i === 0 ? own(part) : part;
    if (said.has(key)) return false;
    said.add(key);
    return true;
  }).join('; ');
}

function parted(v) {
  return Array.isArray(v.parts) && v.parts.length > 0 && v.parts.every(filled);
}

/**
 * #2369: a joined value's definition as « Pourquoi » says one, within its metric. Its own expression is the part
 * another value of the metric writes `<measure> = <it>`: the Entity's column is only the Entity's name for it. When
 * that was said above and the Entity calls it by another name, the measure's name stands for it.
 */
function joinedDefinition(v, said) {
  const measure = filled(v.measure) ? v.measure : v.column;
  const own = (part) => `${measure} = ${part}`;
  const ownSaid = parted(v) && said.has(own(v.parts[0]));
  const definition = unsaid(v, said, own);
  return ownSaid && measure !== v.column ? [measure, definition].filter(filled).join('; ') : definition;
}

function end(c) {
  const o = operand(c.operand);
  if (c.endOperator === 'not_equal') return `${c.column} n'est plus ${o}`;
  if (c.endOperator === 'not_contains') return `${c.column} ne contient plus ${o}`;
  return `${c.column} ${WORDS[c.endOperator] ?? c.endOperator} ${o}`;
}

// A column operand by its name; a numeric literal read from a copy for French digits; any other as the hub wrote it.
function operand(o) {
  if (o.kind === 'column') return o.column;
  if (o.kind === 'numeric' && heldByANumber(String(o.value))) return PLAIN().format(Number(o.value));
  return String(o.value);
}

// A JS number keeps 15 significant digits: past that its French copy would show digits nobody wrote (#2222 review).
function heldByANumber(literal) {
  const digits = literal.split(/[eE]/)[0].replace(/[-+.]/g, '').replace(/^0+/, '');
  return Number.isFinite(Number(literal)) && digits.length <= 15;
}

const HOLDS = {
  '>': (a, b) => a > b, '>=': (a, b) => a >= b, '<': (a, b) => a < b, '<=': (a, b) => a <= b,
  '=': (a, b) => a === b,
};

// #2865: whether the condition holds for the value and no longer for the value cut to its decimals (25.004 > 25 read as
// 25 > 25): the line then shows every digit, as lm's does.
function cutHides(c) {
  const holds = Object.hasOwn(HOLDS, c.operator) ? HOLDS[c.operator] : null;
  if (!holds || typeof c.value !== 'number' || c.operand.kind !== 'numeric') return false;
  const limit = Number(c.operand.value);
  return holds(c.value, limit) && !holds(cutTo(c.value, c.unit), limit);
}

// A value that is not a number keeps its unit too, as lm writes it (#2411: a column landed as text, "0.3" mg/L).
function observed(value, unit, whole = false) {
  if (typeof value === 'number' || isExact(value)) return measure(value, unit, whole);
  return typeof unit === 'string' && unit.trim() !== '' ? `${cell(value)} ${unit}` : cell(value);
}

// heldBy: the source holding the result's date, as the door names it beside the evidence (#2400); a joined result has
// none of its own here
function result(metric, heldBy) {
  if (!isObject(metric) || !Number.isFinite(metric.generation)) return null;
  const lines = [`${metric.title || metric.name} · n° ${metric.generation}`];
  // the result's date, as lm prints it — never an age that drifts while the decision waits
  const asOf = asOfLine(metric.as_of, heldBy);
  if (asOf) lines.push(asOf);
  // #2330: the coverage a cited duration counts its open lines to, as lm says it; an instant written as text only
  const coverage = typeof metric.coverage_as_of === 'string' ? when(metric.coverage_as_of) : null;
  if (coverage) lines.push(`couverture du ${coverage}`);
  return lines;
}

// The data's date, with the source holding it as the door names it (#2400); a source that attests nothing gives no
// date: null, never a guess. A metric's result and a row (#2411) say it alike.
function asOfLine(asOf, heldBy) {
  const at = typeof asOf === 'string' ? when(asOf) : null;
  return at ? withHeldBy(`données du ${at}`, heldBy) : null;
}

// The shape lm's rowLines reads: a list of values, each naming its column; the instant in the reader's time, as `when`.
function rowValues(values) {
  if (!Array.isArray(values)) return null;
  return values.filter((v) => isObject(v) && filled(v.column)).map((v) => {
    const at = typeof v.observed_at === 'string' ? when(v.observed_at) : null;
    return `${valueText(v)}${at ? ` · mesuré le ${at}` : ''}`;
  });
}

// The shape lm's memberLines reads: the members' Entity, how many held the lines of those read, each listed one's values.
function members(m) {
  if (!isObject(m) || !filled(m.entity)) return null;
  if (filled(m.unread)) return [`${m.entity} : non lus — ${m.unread}`];
  if (!Array.isArray(m.listed)) return null;
  const read = m.capped ? `les ${m.read} premiers lus` : `${m.read} lus`;
  const unknown = m.unknown > 0 ? `, ${m.unknown} inconnu${m.unknown > 1 ? 's' : ''}` : '';
  const shown = m.listed.length < m.matched ? `, les ${m.listed.length} premiers listés` : '';
  return [`${m.entity} : ${m.matched} sur ${read}${unknown}${shown}`, ...m.listed.filter(Array.isArray).map((member) =>
    member.filter((v) => isObject(v) && filled(v.column)).map(valueText).join(' · '))];
}

function joined(metrics) {
  if (!Array.isArray(metrics)) return null;
  return metrics.filter(isObject).flatMap((m) => {
    const head = result(m);
    // the row read no result of it: said, never hidden
    if (!head) return typeof m.name === 'string' && m.name ? [`${m.title || m.name} · aucun résultat lu`] : [];
    // #2369: each part once per metric — two metrics may write the same text over other rows
    const said = new Set();
    const values = (Array.isArray(m.values) ? m.values : []).filter(isObject)
      .flatMap((v) => valueLines({ ...v, definition: joinedDefinition(v, said) }));
    return [...head, ...values];
  });
}

// #2369: each part once across the formulas; a formula's own expression is the part another writes `<column> ← <it>`
function composed(formulas) {
  if (!Array.isArray(formulas)) return null;
  const said = new Set();
  return formulas.filter(isObject)
    .flatMap((v) => valueLines({ ...v, definition: unsaid(v, said, (part) => `${v.column} ← ${part}`) }));
}

// One value a decision read, a field's, a joined measure's or a composed figure's: its value with its unit, then its
// definition when that is text with something in it.
function valueLines(v) {
  const line = valueText(v);
  return typeof v.definition === 'string' && v.definition.trim() !== '' ? [line, v.definition] : [line];
}

function valueText(v) {
  return `${v.column} : ${observed(v.value, v.unit)}`;
}

// The group, its keys in the metric's by order (#2225): the stored subject is jsonb, whose keys come sorted by length.
function group(subject, metric) {
  if (!isObject(subject)) return null;
  const parts = groupOrder(Object.keys(subject), isObject(metric) ? metric.by : undefined)
    .map((k) => `${k} ${cell(subject[k])}`);
  return parts.length ? [parts.join(' · ')] : null;
}

/**
 * The group's keys as the metric declares them: by's keys the subject holds, once each, then the subject's other keys
 * in the order received. No by, or one that is not a list of strings, keeps the order received — an old or partial
 * evidence never loses a key of its group.
 */
export function groupOrder(keys, by) {
  if (!Array.isArray(by) || !by.every((k) => typeof k === 'string')) return keys;
  const held = new Set(keys);
  return [...new Set([...by, ...keys])].filter((k) => held.has(k));
}

// The condition was not met there: the group may have been absent, never said to be "outside". A decision entered at
// the first result of a new period (roll: rearm, #2304) says the period instead: each entry that rolled, from its new
// start, in the array's order; an entry without a name or a date drops the section.
function since(enteredSince) {
  if (!isObject(enteredSince)) return null;
  if ('period_started' in enteredSince) {
    const started = enteredSince.period_started;
    const read = (s) => isObject(s) && typeof s.entry === 'string' && s.entry !== '' && typeof s.start === 'string'
      && /^\d{4}-\d{2}-\d{2}$/.test(s.start);
    if (!Array.isArray(started) || !started.length || !started.every(read)) return null;
    return [`nouvelle période : ${started.map((s) => `${s.entry} depuis le ${s.start}`).join(', ')}`];
  }
  if (!Number.isFinite(enteredSince.last_outside_generation)) return null;
  return [`condition non remplie au résultat ${enteredSince.last_outside_generation}`];
}

function disputed(n) {
  if (!Number.isFinite(n)) return null;
  return [n === 0 ? 'non' : `oui — ${n}`];
}

const DAYS = { mon: 'lun', tue: 'mar', wed: 'mer', thu: 'jeu', fri: 'ven', sat: 'sam', sun: 'dim' };

function expected(expects) {
  if (!isObject(expects) || typeof expects.by !== 'string' || !Array.isArray(expects.on)) return null;
  const days = expects.on.length === 7 ? 'tous les jours' : expects.on.map((d) => DAYS[d] ?? d).join(', ');
  return [`avant ${expects.by} (${expects.zone}) — ${days}`];
}

// A date column's deadline is the end of its day in the declared zone: the day, then when it passed there. A
// timestamp's is its instant: read from due_at, in the declared zone — due is the hub's text of a wall clock, which the
// browser would read in its own zone.
function deadline(ev) {
  if (typeof ev.due !== 'string' || ev.due === '') return null;
  const at = when(ev.due_at, ev.zone);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(ev.due)) return [at || ev.due];
  const day = dateFormat({ day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' })
    .format(new Date(`${ev.due}T00:00:00Z`));
  return [at ? `${day} · passée le ${at}` : day];
}

// In UTC and said so, as the message and lm read it: the browser's zone could move it to another day.
function unmoved(ev) {
  const utc = (iso) => { const t = when(iso, 'UTC'); return t && `${t} UTC`; };
  const since = utc(ev.since);
  if (!since) return null;
  const first = utc(ev.first_observed_at);
  return [since, first && `première observation le ${first}`,
    typeof ev.threshold === 'string' && `seuil ${ev.threshold}`].filter(Boolean);
}

const VERDICTS = { healthy: 'livrées comme attendu', undeclared: 'aucune livraison déclarée',
  unavailable: 'état des sources indisponible' };

// A missed source since its first missed deadline, an unchecked one at the first deadline no completed run has judged,
// in its expectation's zone; a paused one with why.
function sources(health) {
  if (!isObject(health)) return null;
  if (Object.hasOwn(VERDICTS, health.status)) return [VERDICTS[health.status]];
  if (health.status !== 'unhealthy' || !Array.isArray(health.sources)) return null;
  return health.sources.filter(isObject).map((s) => {
    const who = `${cell(s.connector)} / ${cell(s.endpoint)}`;
    if (s.state === 'SUSPENDED') return `${who} : en pause${s.reason ? ` (${cell(s.reason)})` : ''}`;
    const since = when(s.since, s.zone);
    if (s.state === 'UNCHECKED') {
      return `${who} : ${since ? `échéance du ${since}` : 'échéance'} pas encore jugée par un passage terminé`;
    }
    return s.state === 'MISSED' ? `${who} : export non livré${since ? ` depuis le ${since}` : ''}` : `${who} : ${cell(s.state)}`;
  });
}

// Every carried column, sorted by name, as the hub wrote it.
function fields(f) {
  if (!isObject(f)) return null;
  return Object.keys(f).sort().map((k) => `${k} : ${cell(f[k])}`);
}

// A decision published before #2281 names it last_delivered; with neither key there is nothing to say.
function lastFile(ev, zone) {
  const key = 'last_file' in ev ? 'last_file' : 'last_delivered' in ev ? 'last_delivered' : null;
  if (key === null) return null;
  return ev[key] == null ? ['aucun lu'] : line(when(ev[key], zone));
}

function line(text) {
  return text ? [text] : null;
}

function lookedBy(proof, zone) {
  const started = isObject(proof) && when(proof.started, zone);
  return started ? [`le passage du ${started} · fichiers inchangés : ${proof.files_unchanged}`] : null;
}
