// The « État » tab's logic (#2695): Lux in a business user's words. The hub gives two verdicts per rule, what the figure
// says and whether its data can be trusted, as codes and instants; this file holds the words, their order and their
// colour. Two answers, never merged into one. Pure, so every sentence is tested here and the component only lays it out.

import { figure, since, when } from './format.mjs';

/** The rules of the app's scope, with their two verdicts. */
export function listVitals(api, scope) {
  return api.json(`/api/lux?scope=${encodeURIComponent(scope)}`, { method: 'GET' });
}

/** The tab is worth showing when the app's scope holds a rule. */
export async function probeVitals(api, scope) {
  const vitals = await api.json(`/api/vitals?scope=${encodeURIComponent(scope)}`, { method: 'GET' });
  return Array.isArray(vitals) && vitals.length > 0;
}

// most serious first: the order of the cards
const BUSINESS = ['critical', 'watch', 'unknown', 'healthy'];
const TRUST = ['failed', 'late', 'unknown', 'unwatched', 'attested'];

const BUSINESS_WORDS = {
  healthy: 'Dans le vert', watch: 'À surveiller', critical: 'Critique', unknown: 'Pas de réponse',
};
const TRUST_WORDS = {
  attested: 'Données à jour',
  unwatched: 'Arrivée des données non surveillée',
  unknown: 'Données à vérifier',
  late: 'Données en retard',
  failed: 'Mise à jour en échec',
};
const TRUST_TONES = { attested: 'ok', unwatched: 'quiet', unknown: 'warn', late: 'warn', failed: 'bad' };

// why there is no business answer
const NO_ANSWER = {
  'result.none': 'Le chiffre n’est pas encore calculé.',
  'value.unknown': 'Le chiffre n’a pas de valeur.',
  'policy.invalid': 'La règle ne correspond plus au chiffre.',
  'evaluation.error': 'Le chiffre n’a pas pu être lu.',
};

const DOUBTS = {
  'delivery.missed': (due) => `Un fichier attendu n’est pas arrivé${due ? ` (prévu le ${due})` : ''}.`,
  'delivery.unchecked': () => 'L’heure d’un fichier attendu est passée. Son arrivée n’a pas encore été vérifiée.',
  'delivery.suspended': () => 'L’arrivée d’une source est en pause.',
  'expectation.none': () => 'Une source ne dit pas quand ses données doivent arriver.',
  'run.failed': (at) => `La dernière lecture d’une source a échoué${at ? ` le ${at}` : ''}.`,
  'run.partial': () => 'La dernière lecture d’une source est incomplète.',
  'run.cancelled': () => 'La dernière lecture d’une source a été arrêtée avant la fin.',
  'content.rows-lost': () => 'Des lignes n’ont pas été prises en compte. Le chiffre est calculé sans elles.',
  'content.encoding-unproven': () => 'Des lettres ont pu être mal lues dans une source.',
  'content.cells-lost': () => 'Des valeurs n’ont pas pu être lues. Le chiffre est calculé sans elles.',
  'content.rows-without-key': () => 'Des lignes sans identifiant n’ont pas été prises en compte.',
  'content.units-unknown': () => 'Des valeurs sont dans une unité inconnue. Le chiffre est calculé sans elles.',
  // a source never read to its end, a figure with no result, a metric that is gone: one sentence true of the three
  'attestation.none': () => 'On ne sait pas encore de quand datent les données.',
  'attestation.depth': () => 'Le chiffre passe par trop d’étapes pour être vérifié.',
  'result.behind': () => 'Les données ont changé depuis le calcul. Un nouveau calcul est attendu.',
  'result.unproven': () => 'Le calcul date d’une version précédente. Un nouveau calcul est attendu.',
  'metric.computation-failed': () => 'Le dernier calcul a échoué.',
  'evaluation.error': () => 'L’état des données n’a pas pu être lu.',
};
// what a source accepts leaving out of the figure (#2720): said with its number, and no doubt
const ACCEPTED = {
  'content.rows-without-key': (n) => (n === 1
    ? '1 ligne sans identifiant, acceptée. Le chiffre est calculé sans elle.'
    : `${figure(n)} lignes sans identifiant, acceptées. Le chiffre est calculé sans elles.`),
  // an older export put back (#2840): the figure and its date are that export's
  'delivery.stepped-back': () => 'Un export plus ancien a été remis en place. Le chiffre et sa date sont les siens.',
};
const UNKNOWN_ACCEPTED = 'Un écart a été accepté dans une source.';   // a newer hub's code: said, never hidden
const MORE_DOUBTS = 'D’autres points restent à vérifier.';   // the hub cut its list, and says so
const UNKNOWN_DOUBT = 'Un point reste à vérifier.';   // a newer hub's code: said, never hidden

const known = (words, key) => (Object.hasOwn(words, key) ? words[key] : null);
const rank = (order, state) => { const i = order.indexOf(state); return i < 0 ? order.indexOf('unknown') : i; };

/** The cards, the most serious first; a rule's own name is shown only when two rules judge figures of the same title. */
export function vitalCards(vitals = [], now = Date.now()) {
  const titles = vitals.map(titleOf);
  const shared = (v) => titles.filter((t) => t === titleOf(v)).length > 1;
  // by what the figure says, then by the trust, then by title
  return [...vitals].sort((a, b) => rank(BUSINESS, a.business) - rank(BUSINESS, b.business)
      || rank(TRUST, a.trust) - rank(TRUST, b.trust)
      || titleOf(a).localeCompare(titleOf(b), 'fr'))
    .map((v) => ({ ...vitalCard(v, now), name: shared(v) ? v.name : null }));
}

function titleOf(v) {
  return v.title || v.name;
}

/**
 * One rule's card: `{id, title, business: {text, tone}, trust: {text, tone}, asOf, why, doubts, accepted, owner}`. « Dans le vert »
 * is green only when the trust confirms it: on data nobody vouches for, it stays grey.
 */
function vitalCard(v, now) {
  const business = known(BUSINESS_WORDS, v.business) ? v.business : 'unknown';   // a newer hub's state: no answer here
  const trust = known(TRUST_WORDS, v.trust) ? v.trust : 'unknown';
  const tone = { critical: 'bad', watch: 'warn', healthy: v.confirmed === true ? 'ok' : 'quiet', unknown: 'quiet' };
  const asOf = when(v.dataAsOf, undefined, now);
  return {
    id: v.name,
    title: titleOf(v),
    business: { text: BUSINESS_WORDS[business], tone: tone[business] },
    trust: { text: TRUST_WORDS[trust], tone: TRUST_TONES[trust] },
    asOf: asOf ? `Données du ${asOf} (${since(v.dataAsOf, now)})` : 'Données sans date',
    why: business === 'unknown' ? known(NO_ANSWER, v.reason) : null,
    doubts: [...new Set([...(v.doubts || []).map((d) => {
      const says = known(DOUBTS, d.code);
      return says ? says(when(d.since, d.zone, now)) : UNKNOWN_DOUBT;
    }), ...(v.omitted > 0 ? [MORE_DOUBTS] : [])])],
    accepted: (v.accepted || []).map((a) => {
      const says = known(ACCEPTED, a.code);
      return says ? says(a.count) : UNKNOWN_ACCEPTED;
    }),
    owner: v.owner ? `Seuils : ${v.owner}` : null,
  };
}
