import { html, Fragment, useState, useEffect, useRef } from '../html.mjs';
import { Refusal, lostAuth, failed } from './refusal.mjs';
import { useMatchMedia } from '../media.mjs';
import { WIDE_QUERY } from '../layout.mjs';
import { dataAsOfLine } from '../format.mjs';
import { whileShown, REFRESH_MS } from '../refresh.mjs';
import {
  scopeMetrics, classQuery, bar, classSentence, capSentence, partitionLabel, groupLine, unclassifiedText, MAX_CHIPS,
  windowSentence, samePlace,
} from '../metrics.mjs';

// The Metrics tab (#2191): the app scope's metrics with a cut; one opened shows its distribution per
// partition (chips), one cut at a time (a switch), each class as a sentence with two bars; a class opened
// shows its groups, under it on a phone and in the side panel on a display. Every figure is the hub's:
// the decisions live in src/metrics.mjs, this draws them. `scope` is the open app's scope.
export function Metrics({ api, scope }) {
  const [list, setList] = useState({ status: 'loading' });
  const [metric, setMetric] = useState(null);     // null | {name, status, data?, kind?, message?}
  const [partition, setPartition] = useState(0);
  const [cut, setCut] = useState(0);
  const [open, setOpen] = useState(null);         // null | {label, status, rows?, truncated?, kind?, message?}
  const listTicket = useRef(0);                   // the list of the scope on screen wins
  const ticket = useRef(0);                       // the last metric asked for wins
  const classTicket = useRef(0);                  // the last class asked for wins
  const rereadTicket = useRef(0);                 // the last reading again of the metric open wins
  const wide = useMatchMedia(WIDE_QUERY);

  useEffect(() => {
    const mine = ++listTicket.current;
    setList({ status: 'loading' });
    api.json('/api/metrics', { method: 'GET' })
      .then((all) => { if (mine === listTicket.current) setList({ status: 'ready', metrics: scopeMetrics(all, scope) }); })
      .catch((e) => { if (mine === listTicket.current && !lostAuth(e)) setList(failed(e)); });
    // leaving the tab, or another scope, drops every answer still on its way
    return () => { listTicket.current += 1; ticket.current += 1; classTicket.current += 1; };
  }, [scope]);

  // #2865: the list, or the metric open and its class, read again in silence while they stay on screen: a failure leaves
  // them, with their age. The partition, the cut and the class open are the user's: found again by their names each time
  // (the metric may be declared otherwise since), or closed.
  async function reread() {
    if (!metric) {
      if (list.status === 'loading') return;
      const mine = ++listTicket.current;
      const all = await api.json('/api/metrics', { method: 'GET' }).catch(() => null);
      if (all && mine === listTicket.current) setList({ status: 'ready', metrics: scopeMetrics(all, scope) });
      return;
    }
    if (metric.status !== 'ready' || (open && open.status === 'loading')) return;
    const [mine, mineClass, turn] = [ticket.current, classTicket.current, ++rereadTicket.current];
    const data = await api.json('/api/metrics/' + encodeURIComponent(metric.name), { method: 'GET' }).catch(() => null);
    if (!data || mine !== ticket.current || mineClass !== classTicket.current || turn !== rereadTicket.current) return;
    const place = samePlace(metric.data.distributions || [], data.distributions || [], { partition, cut });
    setMetric({ name: metric.name, status: 'ready', data });
    setPartition(place.partition);
    setCut(place.cut);
    if (!open) return;
    if (!place.kept) { closeClass(); return; }
    const p = data.distributions[place.partition];
    const c = p.cuts[place.cut];
    const k = c.classes.find((x) => x.label === open.label);
    openClass(c.entry, open.label, p.selector, open.label === null ? c.unclassified : k ? k.count : 0, true);
  }
  const rereadRef = useRef(null);
  rereadRef.current = reread;   // the latest render's: the clock below is set once
  useEffect(() => whileShown(REFRESH_MS, () => rereadRef.current()), []);

  async function choose(name) {
    const mine = ++ticket.current;
    classTicket.current += 1;
    setOpen(null); setPartition(0); setCut(0);
    setMetric({ name, status: 'loading' });
    try {
      const data = await api.json('/api/metrics/' + encodeURIComponent(name), { method: 'GET' });
      if (mine === ticket.current) setMetric({ name, status: 'ready', data });
    } catch (e) {
      if (mine === ticket.current && !lostAuth(e)) setMetric({ name, ...failed(e) });
    }
  }

  // `again`: the class is on screen already, and stays there until its new rows come
  async function openClass(entry, label, selector, count, again = false) {
    const mine = ++classTicket.current;
    if (!again) setOpen({ label, count, status: 'loading' });
    try {
      const data = await api.json('/api/metrics/' + encodeURIComponent(metric.name) + '?'
        + classQuery({ entry, label, selector }), { method: 'GET' });
      if (mine === classTicket.current) {
        setOpen({ label, count, status: 'ready', rows: data.rows || [], columns: data.columns || [], display: data.display });
      }
    } catch (e) {
      if (mine === classTicket.current && !again && !lostAuth(e)) setOpen({ label, count, ...failed(e) });
    }
  }
  function closeClass() { classTicket.current += 1; setOpen(null); }
  function pickPartition(i) { closeClass(); setPartition(i); }
  function back() { ticket.current += 1; classTicket.current += 1; setMetric(null); setOpen(null); }

  if (metric) return html`
    <${Fragment}>
      <button class="door" onClick=${back}>← Métriques</button>
      ${metric.status === 'loading' ? html`<div class="center">…</div>` : null}
      ${metric.status === 'error' ? html`<${Refusal} kind=${metric.kind} message=${metric.message} />` : null}
      ${metric.status === 'ready' ? distribution(metric.data) : null}
    <//>
  `;

  if (list.status === 'loading') return html`<div class="center">…</div>`;
  if (list.status === 'error') return html`<${Refusal} kind=${list.kind} message=${list.message} />`;
  if (list.metrics.length === 0) return html`<div class="center">Aucune métrique classée dans ce périmètre.</div>`;
  return html`${list.metrics.map((m) => html`
    <div class="card ${m.status === 'valid' ? '' : 'invalid'}" role="button" tabindex="0" onClick=${() => choose(m.name)}
         onKeyDown=${onActivate(() => choose(m.name))}>
      <div class="top"><div class="title">${m.title || m.name}</div></div>
      <div class="sub">${m.status === 'valid' ? m.cuts.join(' · ') : m.invalidReason}</div>
    </div>`)}`;

  function distribution(data) {
    const parts = data.distributions || [];
    if (parts.length === 0) return html`<div class="center">Aucune distribution.</div>`;
    const p = parts[Math.min(partition, parts.length - 1)];
    const c = p.cuts[Math.min(cut, p.cuts.length - 1)];
    const asOf = dataAsOfLine(data);
    const toggle = (k, isOpen) => (isOpen ? closeClass() : openClass(c.entry, k.label, p.selector, k.count));
    // the groups the cut leaves out open like a class (#2249): each shows the proof of why it has none
    function unclassifiedCard() {
      const isOpen = Boolean(open && open.label === null);
      const flip = () => (isOpen ? closeClass() : openClass(c.entry, null, p.selector, c.unclassified));
      return html`
        <div class="card metric-class ${isOpen ? 'on' : ''}" role="button" tabindex="0"
             onClick=${flip} onKeyDown=${onActivate(flip)}>
          <div class="top"><span class="sub">${unclassifiedText(c.unclassified)}</span></div>
          ${isOpen && !wide ? opened : null}
        </div>`;
    }
    const groups = open && open.status === 'ready' ? open.rows : null;
    const cap = groups ? capSentence(groups.length, open.count) : null;
    const opened = open ? html`
      <div class="metric-groups" onClick=${(e) => e.stopPropagation()}>
        ${open.status === 'loading' ? html`<div class="center">…</div>` : null}
        ${open.status === 'error' ? html`<${Refusal} kind=${open.kind} message=${open.message} />` : null}
        ${groups ? groups.map((row, i) => {
          // #2524: the hub's display of the class, row by row as the rows (#2523)
          const shown = open.display ? { values: open.display.rows[i], units: open.display.units } : null;
          const g = groupLine(row, open.columns, data.definition, Object.keys(p.within || {}), c.measure, shown);
          return html`<div class="metric-group"><span class="metric-keys">${g.keys}</span>
            <span class="metric-values">${g.values.map((v, j) => html`<span title=${g.titles ? g.titles[j] : null}>${v}</span>`)}</span></div>`;
        }) : null}
        ${groups && groups.length === 0 ? html`<div class="center">Aucun groupe dans cette classe.</div>` : null}
        ${cap ? html`<div class="data-asof">${cap}</div>` : null}
      </div>` : null;
    return html`
      <div class="metric-head">
        <div class="title">${data.title || data.name}</div>
        <div class="sub">${c.entry} · ${c.population} classés${asOf ? ' · ' + asOf : ''}</div>
        ${windowSentence(data.definition, data.materialization && data.materialization.coverageAsOf, (data.rows || [])[0])
          .map((w) => html`<div class="sub">${w}</div>`)}
      </div>
      ${parts.length > 1 && parts.length <= MAX_CHIPS ? html`
        <div class="filterbar-chips">${parts.map((q, i) => html`
          <span class="chip facet ${i === partition ? 'on' : ''}" role="button" tabindex="0"
                onClick=${() => pickPartition(i)} onKeyDown=${onActivate(() => pickPartition(i))}>${chipLabel(q)}</span>`)}</div>` : null}
      ${parts.length > MAX_CHIPS ? html`
        <div class="filterbar-row"><select aria-label="Partition" value=${partition}
                onChange=${(e) => pickPartition(Number(e.target.value))}>
          ${parts.map((q, i) => html`<option value=${i}>${chipLabel(q)}</option>`)}
        </select></div>` : null}
      ${p.cuts.length > 1 ? html`
        <div class="mode-switch" role="tablist">${p.cuts.map((k, i) => html`
          <button role="tab" aria-selected=${i === cut} class=${i === cut ? 'on' : ''}
                  onClick=${() => { closeClass(); setCut(i); }}>${k.entry}</button>`)}</div>` : null}
      ${data.distributionTruncated ? html`<div class="refusal">Toutes les partitions ne sont pas affichées.</div>` : null}
      ${c.classes.map((k) => {
        const isOpen = Boolean(open && open.label === k.label);
        const groupsBar = bar(k.countShare);
        const valueBar = bar(k.share);
        return html`
          <div class="card metric-class ${isOpen ? 'on' : ''}" role="button" tabindex="0"
               onClick=${() => toggle(k, isOpen)} onKeyDown=${onActivate(() => toggle(k, isOpen))}>
            <div class="top"><span class="metric-label">${k.label}</span><span class="sub">${classSentence(k)}</span></div>
            ${groupsBar ? html`<div class="metric-bar groups"><i style=${groupsBar}></i></div>` : null}
            ${valueBar ? html`<div class="metric-bar value"><i style=${valueBar}></i></div>`
              : k.share !== null && k.share !== undefined ? html`<div class="sub">total mêlé de valeurs négatives</div>` : null}
            ${isOpen && !wide ? opened : null}
          </div>`;
      })}
      ${c.unclassified > 0 ? unclassifiedCard() : html`<div class="data-asof">${unclassifiedText(c.unclassified)}</div>`}
      ${open && wide ? html`
        <div class="panel"><button class="panel-close" onClick=${closeClass} aria-label="Fermer">✕</button>
          <div class="title">${c.entry} · ${open.label === null ? 'non classés' : open.label}</div>${opened}</div>` : null}
    `;
  }
}

/** Enter or Space on a role="button": the same as a tap. */
function onActivate(act) {
  return (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); act(); } };
}

/** A partition's chip or option: its keys, a dash when it has none to say. */
function chipLabel(partition) {
  return partitionLabel(partition.within) || '—';
}
