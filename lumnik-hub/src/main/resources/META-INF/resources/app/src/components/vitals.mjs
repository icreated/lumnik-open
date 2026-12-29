import { html, useState, useEffect } from '../html.mjs';
import { Refusal, lostAuth, failed } from './refusal.mjs';
import { listVitals, vitalCards } from '../vitals.mjs';

const REFRESH_MS = 5 * 60 * 1000;

// The « État » tab (#2695): one card per rule of the app's scope, the most serious first. What the figure says and
// whether its data can be trusted stand side by side; the words live in src/vitals.mjs, this draws them.
export function Vitals({ api, scope }) {
  const [list, setList] = useState({ status: 'loading' });

  // The state is this moment's: a screen left open reads it again, or it would stay green on data that went late.
  useEffect(() => {
    let ticket = 0;   // the last read wins; leaving the tab, or another scope, drops every one still on its way
    const read = () => {
      if (document.hidden) return;
      const mine = ++ticket;
      listVitals(api, scope)
        .then((a) => { if (mine === ticket) setList({ status: 'ready', cards: vitalCards(a.vitals) }); })
        .catch((e) => { if (mine === ticket && !lostAuth(e)) setList(failed(e)); });
    };
    setList({ status: 'loading' });
    read();
    const timer = setInterval(read, REFRESH_MS);
    document.addEventListener('visibilitychange', read);
    return () => { ticket += 1; clearInterval(timer); document.removeEventListener('visibilitychange', read); };
  }, [scope]);

  if (list.status === 'loading') return html`<div class="center">…</div>`;
  if (list.status === 'error') return html`<${Refusal} kind=${list.kind} message=${list.message} />`;
  if (list.cards.length === 0) return html`<div class="center">Aucune règle dans ce périmètre.</div>`;
  return html`${list.cards.map((c) => html`
    <div class="card vital" key=${c.id}>
      <div class="top"><div class="title">${c.title}</div></div>
      <div class="verdicts">
        <span class="verdict ${c.business.tone}">${c.business.text}</span>
        <span class="verdict ${c.trust.tone}">${c.trust.text}</span>
      </div>
      ${c.why ? html`<p>${c.why}</p>` : null}
      ${c.doubts.map((d) => html`<p>${d}</p>`)}
      ${c.accepted.map((a) => html`<p class="accepted">${a}</p>`)}
      <div class="foot">${[c.asOf, c.owner, c.name].filter(Boolean).join(' · ')}</div>
    </div>`)}`;
}
