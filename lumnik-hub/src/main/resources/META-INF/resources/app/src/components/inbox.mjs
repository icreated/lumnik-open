import { html, Fragment, useState, useEffect, useRef } from '../html.mjs';
import { since } from '../format.mjs';
import { Refusal } from './refusal.mjs';
import { Detail } from './detail.mjs';
import { useMatchMedia } from '../media.mjs';
import { WIDE_QUERY } from '../layout.mjs';
import { listInbox, treat, openCount, getDecision, decisionSections, settle, explainDecision, explanationOf, offersExplanation,
  settleExplanation } from '../inbox.mjs';

// C1-C4: the Décisions tab — ported from the spike's renderInbox (m/index.html ~L480-515).
// Open decisions come first, prominent with an ack button; acked ones follow, dim with a "traité" label. One treated here
// keeps its place until the tab is read again.
// `onBadge` feeds the unacked count up to app.mjs after every successful load (C3) so the tab
// badge (and the boot-time quiet refresh) both stay in sync with one source of truth: this list.
// A card opens its decision's detail (#2222): the Fiches' sheet on a phone, its panel on a wide screen. With a model on
// the hub (`explains`), the sheet offers the model's sentence beside the detail, never in place of it (#2223).
export function Inbox({ api, scope, onBadge, explains }) {
  const [list, setList] = useState(null); // {entries, more}, null = loading
  const shown = useRef(null); // the same, read after an await
  const [error, setError] = useState(null); // {kind, message} — blocks the tab
  const [acking, setAcking] = useState(null); // id currently in flight — guards double-submit
  const [opened, setOpened] = useState(null); // {id, token, status: 'loading'|'ready'|'error', payload | kind, message}
  const openings = useRef(0);
  const wide = useMatchMedia(WIDE_QUERY);

  async function load() {
    try {
      show(await listInbox(api, scope));
    } catch (e) {
      setError({ kind: e.kind || 'error', message: e.message || String(e) });
    }
  }

  function show(next) {
    shown.current = next;
    setList(next);
    onBadge(openCount(next));
  }

  useEffect(() => { load(); setOpened(null); }, [scope]);

  async function open(id) {
    const token = ++openings.current; // one per opening: the same decision opened twice is two openings
    setOpened({ id, token, status: 'loading' });
    let next;
    try {
      next = { id, token, status: 'ready', payload: await getDecision(api, id, scope) };
    } catch (e) {
      next = { id, token, status: 'error', kind: e.kind || 'error', message: e.message || String(e) };
    }
    setOpened((o) => settle(o, token, next)); // a late answer never reopens or replaces another opening
  }

  // The model's sentence for the decision of the opening `token`: an answer for a sheet closed or reopened meanwhile drops.
  async function explain(id, token) {
    setOpened((o) => settleExplanation(o, token, { status: 'pending' }));
    let next;
    try {
      next = explanationOf(await explainDecision(api, id, scope));
    } catch (e) {
      next = { status: 'unavailable' }; // no model, the model failing, the network: the detail stands alone
    }
    setOpened((o) => settleExplanation(o, token, next));
  }

  async function ack(id) {
    setAcking(id);
    try {
      await api.json(`/api/inbox/${id}/ack`, { json: {} }); // the ack IS an event (C2)
      show(treat(shown.current, id)); // in place: see treat; the list as it is now, another one treated meanwhile
      // the ack's 200 is final (idempotent): the open detail shows it treated without asking again
      setOpened((o) => (o && o.id === id && o.status === 'ready' ? { ...o, payload: { ...o.payload, acked: true } } : o));
    } catch (e) {
      setError({ kind: e.kind || 'error', message: e.message || String(e) });
    } finally {
      setAcking(null);
    }
  }

  if (error) return html`<${Refusal} kind=${error.kind} message=${error.message} />`;
  if (list === null) return html`<div class="center">…</div>`;

  const ackButton = (d) => d.acked
    ? html`<span class="treated">✓ traité</span>`
    : html`<button class="ack-btn" disabled=${acking === d.id} onClick=${() => ack(d.id)}>✓ Traiter</button>`;

  const decisionBody = (d) => html`
    <${Fragment}>
      <h2>${d.message}</h2>
      <div class="subkey">${`${d.process} · ${since(d.occurredAt)}`}</div>
      ${decisionSections(d).map(s => html`
        <div class="field">
          <div class="lbl">${s.label}</div>
          <div class="val">${s.lines.map(line => html`<div>${line}</div>`)}</div>
        </div>
      `)}
      ${offersExplanation(d, explains) ? explanation(d) : null}
      <div class="row">${ackButton(d)}</div>
    <//>
  `;

  const explanation = (d) => {
    const x = (opened && opened.explanation) || {};
    const pending = x.status === 'pending';
    return html`
      <div class="explanation">
        ${x.status === 'explained' ? html`
          <div class="by">Rédigé par le modèle, à partir des preuves seules</div>
          <p>${x.text}</p>` : null}
        ${x.status === 'refused'
          ? html`<p class="note">Le modèle n’a pas su l’expliquer sans s’écarter des preuves. Le détail ci-dessus fait foi.</p>`
          : null}
        ${x.status === 'unavailable' ? html`<p class="note">Explication indisponible pour le moment.</p>` : null}
        ${x.status === 'explained' ? null : html`
          <button class="explain-btn" disabled=${pending} onClick=${() => explain(d.id, opened.token)}>
            ${pending ? 'Le modèle rédige…' : 'Expliquer'}
          </button>`}
      </div>
    `;
  };

  return html`
    <${Fragment}>
      ${list.entries.length === 0
        ? html`<div class="center">Aucune décision — rien ne t’attend.</div>`
        : list.entries.map(d => html`
          <div key=${d.id} class=${'decision' + (d.acked ? ' done' : '')}>
            <div class="open" role="button" tabindex="0" onClick=${() => open(d.id)}
                 onKeyDown=${e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open(d.id); } }}>
              <div class="msg">${d.message}</div>
              <div class="sub">${`${d.process} · ${since(d.occurredAt)}`}</div>
            </div>
            <div class="row">${ackButton(d)}</div>
          </div>
        `)}
      ${list.more ? html`<div class="center">D’autres décisions, plus anciennes, attendent : traite celles-ci pour les voir.</div>` : null}
      ${opened ? html`<${Detail} data=${opened} wide=${wide} onClose=${() => setOpened(null)} body=${decisionBody} />` : null}
    <//>
  `;
}
