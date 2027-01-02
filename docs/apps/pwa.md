# The PWA — your data in your pocket

The hub rendered on a phone. `/app/` is served by the hub itself: no app store, no build step.
It installs from the browser like any PWA. One hub can serve several teams; `?m=` selects the app.
The demo app uses French labels, but the app definition is language-neutral.

## Declare a business app

A business app is a `kind: App` manifest: a title, a scope, an icon. The demo desk's:

```yaml
--8<-- "docs/apps/demo/apps/20-desk.yaml"
```

```
$ lm app apply -f docs/apps/demo/apps/20-desk.yaml
Applied app "desk" → scope desk
  default app — "clients" is no longer the default
$ lm app list
NAME     TITLE         SCOPE    ICON     ACCENT   BACKGROUND  DEFAULT  TABS
clients  Clients       clients  clients  #8b7ff0  #14121f              (all)
desk     Clients ACME  desk     clients  #8b7ff0  #14121f     yes      (all)
stock    Stock         stock    stock    #8b7ff0  #14121f              (all)
```

Then two more gestures, or the app opens empty:

1. **Apply the views** that the app reads: `lm view apply -f docs/apps/demo/views/10-customers.yaml`
   ([Views](views.md)).
2. **Grant the users** the `scope:desk` role in Keycloak
   ([Tenants, users & scopes](../security/identity-admin.md#grant-or-revoke-a-business-scope)).

The PWA reads the apps at every login: no rebuild, no redeploy.

| Field | Says |
|---|---|
| `icon` | one of `clients`, `stock`, `generic`, `event`, `alert`, `contract`. No upload. |
| `theme` | `accentColor` and `backgroundColor`, both optional. The accent is checked for contrast: it is also the chat bubble's background. |
| `default` | the app an address without `?m=` opens. At most one. To move it, apply another app with `default: true`. |
| `tabs` | which tabs, in which order. Absent: every tab the hub offers. [Choosing the tabs](#choosing-the-tabs). |

- Change an app: `lm app get desk > desk.yaml`, edit, `lm app apply -f desk.yaml`.
- Remove it: `lm app rm desk`, for good, with no prompt.
- The default app is not removed, and not re-applied without `default: true`. Both answer
  `cannot remove the last default app — apply a different app with default: true first, which demotes this one automatically`.

## Open it on a phone

```
https://<your-host>/app/            # the app declared default: true
https://<your-host>/app/?m=desk     # the desk app
```

A phone installs a PWA only from an `https` address. The self-host stack has a
[TLS proxy](../deploy.md#one-https-origin-the-tls-proxy) for that; on a LAN address, the phone
must trust its certificate first ([how](../deploy.md#trust-the-local-certificate-on-a-phone)).
`Invalid parameter: redirect_uri` at the sign-in: run `deploy/selfhost/up.sh` again after the proxy.

1. Open `https://<host>/app/?m=desk` and sign in.
2. **iOS Safari:** Share → *Add to Home Screen*. **Android Chrome:** the install prompt, or ⋮ →
   *Add to Home screen*.
3. The icon and name are the app's own. Each app is its own home-screen icon.

For a fleet of phones, push the proxy's certificate and the app's address through your MDM.

An unknown `?m=`, or an app of a scope the user does not hold:

![Unknown app: check the link or contact your integrator](img/pwa-06-unknown-app.png){ width="260" }

## What the business user sees

**A screen left open refreshes itself**, every 5 minutes and when the user comes back to the app. Nobody has to
reload.

- Without the network, the last page stays on screen and its age grows.
- A map does not refresh itself: go back to the list, or change a filter.

The screens below are the desk app on a phone, against the demo desk.

### Records — the saved views

![The Records tab lists the views of the desk scope](img/pwa-01-fiches.png){ width="260" }
![The customer list as cards, with the filter bar](img/pwa-02-list.png){ width="260" }
![A customer's record, with the ERP and CRM disagreement on the city](img/pwa-03-detail.png){ width="260" }

- **One view** for the app's scope: it opens directly. **Several:** a picker. **None:** an amber
  message asking for one.
- A view opens on its first 50 rows. **Next ›** and **‹ Previous** move a page.
- **Filters are built, not typed:** a column, an operator, a value. A text column offers
  *contient* (contains) and *=*; a number or a date also offers `<` and `>`; declared values use a list. Each filter is
  a chip; tap it to remove it. The unit beside the value is the stored one, and
  [the filter compares in it](views.md#filter-grammar).
- **Numbers are written in your [locale](../units.md#how-a-tenant-reads-figures-kind-units):** *9 999 999 999,99 EUR*
  in French. Every decimal stored is shown: *77,00 EUR*, not *77 EUR*. The tooltip gives the number as stored.
  Two are never rewritten: the first column, and a whole number with no unit. They may be a code or a year.
- **Tap a row:** its record opens, ending with its conflicts and ambiguities — here, the city of P-1008: *Lyon*
  in the ERP, *Villeurbanne* in the CRM.
- The data age is the time since what the oldest source of the rows shown attests: a file's time, or
  when a database was last asked ([the rule](metrics.md#what-data-as-of-tells-you)). An integrator
  who holds the source's scopes also sees its name after the age:
  `(source la plus ancienne : acme-desk-crm/default)` ([which source](metrics.md#which-source-holds-the-date)).
- **A view declared with a map** gets a **Liste · Carte** switch: one dot per row, tap a dot to open
  its record. See [On a map](views.md#on-a-map).

![The customers around the depot, on a map](img/pwa-07-map.png){ width="260" }

### Inbox — decisions

![The desk's inbox: two orders in dispute and a late delivery to acknowledge, a large order already acknowledged](img/pwa-04-decisions.png){ width="260" }

- The **Décisions** tab, newest first. **✓ Traiter** is the same ack as `lm inbox ack`: a treated
  decision is dimmed and reads « ✓ traité ».
- The badge on the tab counts the open decisions.
- **New decisions wait behind a button.** The list does not move under the user's finger: they tap
  « 2 nouvelles décisions — afficher » to see them (the picture below).
- It shows the open app's scope only, even to a user who holds more. `lm inbox` lists every scope
  the user holds ([who sees which decision](inbox.md#who-sees-which-decision)).
- **Tap a decision:** its detail opens. A decision of a process on a metric says why, from which
  result, since when, and what would end it ([The detail of one decision](processes-metrics.md#the-detail-of-one-decision)).
  A decision on a row says each value it read, with its unit and when it was measured (« Valeurs
  lues »), then how recent its data was (« Données »):
  [What a decision on a row cites](processes.md#what-a-decision-on-a-row-cites).
  A date of another year says its year: *29 déc. 2024 à 10:00*.
  A value just over its limit keeps its digits: *0,05004* for a limit of *0,05*. **✓ Traiter** is there too.
- **Expliquer:** the model puts the decision into a sentence or two, from its evidence only, below the
  detail and marked as the model's. Shown when the hub has a model and says the decision is explainable: a
  decision of a process on a metric, a descent of a table of bands included ([what it may
  say](processes-metrics.md#the-models-explanation)).

![Two new decisions came: a button above the tabs shows them](img/pwa-12-new-decisions.png){ width="260" }
![A decision's detail: why, the result, the group, since when, what would end it](img/pwa-08-decision.png){ width="260" }

The detail says why and what would end it (« Pourquoi », « Prendrait fin »); the model's sentence
names the group and its values. A formula's definition lists each formula and measure it reads, then
its `over:` rows. Within « Pourquoi », each of these is written once, under the first value that reads
it. A later value shows its figure, and only what is new. The two sections of a decision on rows do
the same:

- « Métriques jointes »: each metric writes each part once. Two metrics may show the same part:
  each computes it over its own rows. A value whose formula is already written above shows only the
  metric's name for it, when the entity calls the column by another name.
- « Chiffres composés »: a column two formulas read is written under the first. A formula over a
  window always shows its whole definition, with its window.

Any other value shows its whole definition, and so does every value of a decision recorded by an
earlier version.

### Chat — ask your data (Pro)

![A question, its answer, and the disputed record named](img/pwa-05-chat.png){ width="260" }

- The same guarded ask as `lm ask`, bound to the app's scope. The SQL is folded under the answer.
- When the answer filters on a disputed value, an amber block names the record and the value used.
- A follow-up such as *And in Paris?* continues the previous question. lumnik shows the full question
  it answered; read it before trusting the figure.
- The context chip shows the question that the next message continues. Tap it to ask on its own.
  **New conversation** clears the thread. A reload forgets it; nothing is stored.
- A phrase such as *the second one* points at a result row that lumnik does not keep. The chat asks
  for an explicit value instead.

### Search

Present on a hub with [Search](../search/querying.md), for a user who may read an index. A word or
two, then **Search**: ranked results, matched words highlighted.

- It searches only the app's scope.
- Counted values (a city, a segment) appear as chips: tap one to narrow.
- A result opens its record, read-only, with each source's value where they disagree.

### Metrics

Present when the app's scope holds a [metric](metrics.md) that classifies its groups (a
[`pareto`, `preset: abc` or `quantile`](metrics-across.md)). Tap a metric: its classes, each one
read as a sentence, *4 · 36,4 % du nombre → 86,6 % de la valeur*, with two bars: the share of the
groups (violet) and the share of the value (amber).

![The ABC of the demo's products, class A open on its four products](img/pwa-08-metrics-abc.png){ width="260" }
![The demo's quartiles, Q4 the upper one](img/pwa-09-metrics-quartiles.png){ width="260" }

- Tap a class to see its groups, largest first. On a display they open in the side panel.
- Each group shows its measures with their units. With more than one measure, each value says
  its measure's name. An amount whose unit is a currency code (`EUR`, `USD`, `JPY`) shows at least
  that currency's decimals: *315 383,70 EUR*, *1 200 JPY*. An average keeps its third decimal:
  *1,859 EUR*.
- Any other number shows at most 4 decimals, a share in `%` at most 2. A very small one is still
  readable: *0,00025 mg/L*, never *0*.
- A metric with `within` shows one chip per population (a warehouse, a status). A metric with
  several classifications shows a switch.
- Every figure is the hub's, read in one pass with the groups. A class of more than 1,000 groups
  says *1 000 premiers sur 1 480*. When there are too many populations to show, the screen says so.
- A bar is drawn only for a share between 0 and 100. A quartile whose value mixes positive and
  negative amounts shows its number alone.
- Read-only: no action on a group yet.

![The same ABC on a display: class A in the side panel](img/pwa-10-metrics-display.png)

### État — can I trust the figure?

Present when the app's scope holds a [vital](lux.md#declare-a-vital), a rule over one figure. One card
per rule, the most serious first. Each card gives two answers, and never mixes them:

- **What the rule says of the figure:** « Dans le vert », « À surveiller », « Critique », or
  « Pas de réponse » with why.
- **Whether its data can be trusted:** « Données à jour », « Arrivée des données non surveillée »,
  « Données à vérifier », « Données en retard », « Mise à jour en échec ».

![The accounting export did not come: the share is in the green, its data is late](img/pwa-11-state.png){ width="260" }

The example is [the one of Lux](lux.md#the-example), its deadline moved to the evening.

- The date of the data is always there. When there is a doubt, a sentence says which one. When there
  are too many to list, the card says that others remain.
- When a source [accepts rows without a key](lux-repairs.md#what-lux-does-not-see), a grey sentence gives their number:
  « 3 lignes sans identifiant, acceptées. Le chiffre est calculé sans elles. » It is not a doubt: the card
  stays green.
- « Dans le vert » is green only when the data is up to date. Otherwise it stays grey.
- A source without an [expected delivery](../connectors/expected-delivery.md#a-file-that-did-not-come-an-expected-delivery)
  is grey: nobody declared when its data must come.
- The card names no source, no file and no run. The integrator reads them in
  [`lm status`](lux.md#read-lm-status), which gives the same two answers.
- The card does not show the figure itself. A card is called by its metric's `title`: write one that people know.

## Choosing the tabs

| Tab | Shown |
|---|---|
| Records | always |
| Inbox | always |
| Chat | on lumnik Pro, AI on |
| Search | on a hub with Search, for a user who may read an index |
| Metrics | when the app's scope holds a valid metric that classifies its groups |
| État | when the app's scope holds a vital |

To show fewer, or reorder them, list them in the app's manifest:

```yaml
spec:
  tabs: [fiches, inbox]
```

- The manifest names are `fiches`, `inbox`, `chat`, `search`, `metrics`, and `state` (the État tab).
- Refused at apply: an empty list, a tab named twice, more than 16 tabs.
- The app opens on the first tab of the list that the hub has.
- A tab the hub does not have is accepted, with a warning. It appears the day the hub has it, so
  the same manifest works on Open and on Pro:

    ```
    $ lm app apply -f desk-app.yaml
    Applied app "desk" → scope desk
      tabs: fiches, inbox, search
    ! desk-app.yaml — 0 error(s), 1 warning(s)

      WARN     spec.tabs[2]
              tab 'search' is not offered by this hub; the declaration is kept and takes effect when a module offering it is active
              → offered here: [fiches, inbox, metrics, state]
    ```

- Hiding a tab locks nothing: who may read what is still decided by roles and scopes.
- What a hub offers in the first place: [Choosing what your hub offers](../choosing-what-your-hub-offers.md).

### Enabling Search for an app

1. **A Search provider in the hub** ([choosing a provider](../search/search-indexes.md#choosing-a-provider)).
2. **Entities carrying the app's scope.**
3. **A search index over them:** `lm search apply -f index.yaml` ([declare one](../search/search-indexes.md)).
   The hub builds it within a minute.
4. **The tab in the app's list,** if the app lists its tabs: add `search`.

`lm search status` shows whether each index is built and fresh.

## On a tablet, on a display

| Width | Records | Navigation | Record |
|---|---|---|---|
| phone | cards | bottom tabs | bottom sheet |
| tablet (≥ 640 px) | table | bottom tabs | bottom sheet |
| display (≥ 900 px) | table | left rail | side panel |

## Sign-in, offline

- Users sign in with their Keycloak account. Closing the tab ends the session.
- A refused scope shows the amber refusal, never a broken screen.
- **Your own IdP:** its client for the app needs the audience `lumnik-backend`
  ([Bring your own IdP](../security/byo-idp.md)).
- Offline, the app reports that data will return with the network and offers **Retry**. It never
  shows stale rows: only the app shell is kept on the phone.
- When the phone has the network and the hub is down, the app says « Le hub ne répond pas (502) », with the status it
  got, and offers the same **Retry**.
- An account without the `lm_user` role reads « Ton compte n'a pas accès à cette application »: grant the role, then the
  user signs in again.

## See also

- [kind: View](views.md) — the lists the Records tab shows.
- [Inbox](inbox.md) — the decisions behind the Décisions tab.
- [Scopes](../rag/scopes.md) — the boundary the whole app lives within.
