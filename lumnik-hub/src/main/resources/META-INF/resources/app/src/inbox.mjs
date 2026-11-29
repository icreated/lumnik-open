// The Décisions tab's reads: the open app's decisions (#2220), for its list and its badge alike, and one decision's
// detail (#2222). The hub narrows to the scope; this client never widens.
import { amount, measure } from './metrics.mjs';
import { cell } from './format.mjs';
import { WORDS } from './filters.mjs';

export function listInbox(api, scope) {
  return api.json(`/api/inbox?limit=50&all=true&scope=${encodeURIComponent(scope)}`, { method: 'GET' });
}

/** What the badge counts: the decisions not yet treated. */
export function openCount(list) {
  return list.filter((e) => !e.acked).length;
}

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

/** The action is offered when the hub has a model to ask (`me`) and the decision is a metric's: its evidence says so. */
export function offersExplanation(d, explains) {
  return explains === true && isObject(d) && isObject(d.evidence) && isObject(d.evidence.metric);
}

/** An explanation's state lands only in the opening that asked for it — the same rule as `settle`, by its token. */
export function settleExplanation(opened, token, explanation) {
  return opened && opened.token === token ? { ...opened, explanation } : opened;
}

const PLAIN = new Intl.NumberFormat('fr-FR', { maximumFractionDigits: 20 });

/**
 * A decision's detail in French (#2222, spec §7): labelled sections, every word from the door's answer. The why and the
 * end come from the hub's reading; the result, the group, since when and the disputed count from the evidence, each
 * section on its own — one of an unexpected shape is left out, the others shown.
 */
export function decisionSections(d) {
  const ev = isObject(d && d.evidence) ? d.evidence : {};
  const reading = d && isObject(d.reading) && Array.isArray(d.reading.conditions) ? d.reading : null;
  return [
    ['Pourquoi', () => reading && why(reading.conditions, ev.margin)],
    ['Résultat', () => result(ev.metric)],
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

function why(conditions, margin) {
  return conditions.flatMap((c) => {
    let line = `${c.column} ${WORDS[c.operator] ?? c.operator} ${operand(c.operand)} : ${observed(c.value, c.unit)}`;
    if (isObject(margin) && margin.column === c.column && Number.isFinite(margin.distance_inside)) {
      const side = String(margin.operator).startsWith('<') ? 'en dessous du seuil' : 'au-dessus du seuil';
      line += `, ${amount(margin.distance_inside, c.unit)} ${side}`;
    }
    return c.definition ? [line, c.definition] : [line];
  });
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
  if (o.kind === 'numeric' && heldByANumber(String(o.value))) return PLAIN.format(Number(o.value));
  return String(o.value);
}

// A JS number keeps 15 significant digits: past that its French copy would show digits nobody wrote (#2222 review).
function heldByANumber(literal) {
  const digits = literal.split(/[eE]/)[0].replace(/[-+.]/g, '').replace(/^0+/, '');
  return Number.isFinite(Number(literal)) && digits.length <= 15;
}

function observed(value, unit) {
  return typeof value === 'number' ? measure(value, unit) : cell(value);
}

function result(metric) {
  if (!isObject(metric) || !Number.isFinite(metric.generation)) return null;
  const lines = [`${metric.title || metric.name} · n° ${metric.generation}`];
  const asOf = new Date(metric.as_of);
  // the result's date, as lm prints it — never an age that drifts while the decision waits
  return metric.as_of && !Number.isNaN(asOf.getTime())
    ? [...lines, `données du ${DAY.format(asOf)} à ${TIME.format(asOf)}`]
    : lines;
}

const DAY = new Intl.DateTimeFormat('fr-FR', { day: 'numeric', month: 'short' });
const TIME = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit' });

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

// The condition was not met there: the group may have been absent, never said to be "outside".
function since(enteredSince) {
  if (!isObject(enteredSince) || !Number.isFinite(enteredSince.last_outside_generation)) return null;
  return [`condition non remplie au résultat ${enteredSince.last_outside_generation}`];
}

function disputed(n) {
  if (!Number.isFinite(n)) return null;
  return [n === 0 ? 'non' : `oui — ${n}`];
}
