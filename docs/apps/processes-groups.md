# Processes — groups

> A zone has detectors, a site has zones. Name the detectors behind a zone's alert, and raise one alert when a whole site goes dark.

Start with [Processes](processes.md) for the manifest.

**After each run, wait for its decisions** before you read the inbox: `lm run get ID --wait-evaluated`
([why](processes.md#wait-for-a-runs-decisions)). The screens leave it out.

!!! note "Write the files with your own times"
    These examples read the clock, so their files do not ship. Each one is printed below: save it in
    [your tenant's folder](demo-desk.md#landing-the-sources), under the name its connector reads, with times a few minutes old.

| You want to | The key |
|---|---|
| name each silent detector in the zone's decision | [`emit.members`](#the-members-that-put-it-there) |
| keep the zones silent while their site is dark | [`held_by`](#one-fault-one-obligation) |

## The members that put it there

A zone's coverage is no longer attested when one of its detectors was not heard within its period.
The technician goes to a detector, not to a zone: `emit.members` has the decision name each one.

```yaml
--8<-- "docs/apps/demo/processes/90-fire-zone-not-attested.yaml"
```

The zone (`78-fire-zone.yaml`) and its detectors (`79-fire-detector.yaml`) are two Entities of the
`fire` scope. At 11:46:08 every detector of Z-14 is heard, except D-144, never heard; the period is 3
minutes. At 11:48:25, D-142 is heard again:

```text
detector,zone,last_heartbeat_at,heartbeat_minutes
D-141,Z-14,2026-12-13 11:46:08,3
D-142,Z-14,2026-12-13 11:48:25,3
D-143,Z-14,2026-12-13 11:46:08,3
D-144,Z-14,,3
D-151,Z-15,2026-12-13 11:48:25,3
```

At 11:49 the zone's oldest heartbeat is past its period:

```console
$ lm inbox get 16
DECISION   16 · fire-zone-not-attested · 2026-12-13 12:49 · open
MESSAGE    Zone Z-14 (Quai de chargement): coverage not attested
KEY        Z-14
READ       oldest_heartbeat: 2026-12-13T11:46:08Z
           heartbeat_minutes: 3
           zone: Z-14
           label: Quai de chargement
DATA AS OF 2026-12-13 12:48 (held by acme-fire-zones/default)
MEMBERS    FireDetector: 2 of the 4 read, 1 unknown
           detector: D-141 · last_heartbeat_at: 2026-12-13T11:46:08Z
           detector: D-143 · last_heartbeat_at: 2026-12-13T11:46:08Z
```

- **The members** are the detectors whose `zone` is the zone's, read when it decides. D-151, of
  zone Z-15, is not one of them.
- **`when`** are lines of a member, in a process line's grammar, the clock included, judged at the
  decision's instant. Without `when`, every member of the group is listed. D-142, heard again, is
  not silent. D-144, never heard, is not either: its line is unknown, never true — `1 unknown`
  counts it apart, so a member never heard is not lost from sight.
- **`order`** lists them by one column, smallest first, an empty value last; **`limit`** (1 to 100,
  20 by default) cuts the list. `2 of the 4 read` counts all the members in the lines and all those
  read; past the limit, `MEMBERS` says `the first … listed`. A group of more than 10,000 members is
  read up to 10,000, said `of the first 10000 read`.
- **Frozen with the decision.** The list is `evidence.members`. The app shows it under *Membres*;
  the decisions Export carries it in its `evidence` column, as the webhook does.

  ```console
  $ lm inbox get 16 -o json | jq .evidence.members
  {
    "read": 4,
    "entity": "FireDetector",
    "listed": [
      [
        {
          "unit": null,
          "value": "D-141",
          "column": "detector",
          "observed_at": null
        },
        {
          "unit": null,
          "value": "2026-12-13T11:46:08Z",
          "column": "last_heartbeat_at",
          "observed_at": null
        }
      ],
      [
        {
          "unit": null,
          "value": "D-143",
          "column": "detector",
          "observed_at": null
        },
        {
          "unit": null,
          "value": "2026-12-13T11:46:08Z",
          "column": "last_heartbeat_at",
          "observed_at": null
        }
      ]
    ],
    "matched": 2,
    "unknown": 1
  }
  ```

  `entity` is the members' Entity. `read`, `matched` and `unknown` are the counts `MEMBERS` shows.
  `listed` holds each member's `fields`, as `evidence.row` cites a value: its unit and `observed_at`
  come from the members' Entity's `columns:`, `null` when it declares none.

- **Members that cannot be read** — their Entity applied again without the `on` column, or removed
  since the Process — never hold the decision back: it is made, and `MEMBERS` says `not read`.
- **A Process on rows only.** A metric's group decision cites its metric; `emit.members` there is
  refused.
- **Refused at apply:** an Entity with no view in the Process's scope, and an `on` column, a line,
  a field or an `order` that is not a column of its view or of the row:

```console
$ lm process apply -f docs/apps/demo/processes/91-refused-members-field.yaml
Error: API error 400: spec.emit.members.fields names battery — not a column of connector.v_firedetector
```

## One fault, one obligation

When a site's gateway stops, every detector of the site falls silent at once: the site is dark, and
each of its zones is no longer attested. The field team needs one obligation, the site's: its zones
have nothing of their own to fix while the gateway is down. `held_by` says so on the zones' Process:

```yaml
--8<-- "docs/apps/demo/processes/92-fire-site-dark.yaml"
```

```yaml
--8<-- "docs/apps/demo/processes/93-fire-zone-held.yaml"
```

The sites (`77-fire-site.yaml`) and the zones (`78-fire-zone.yaml`, with each zone's `site`) are two
Entities of the `fire` scope. At 21:45:33 every detector is heard. Site S2 goes dark after 3
minutes; S1 may stay unheard 10:

```text
site,label,gateway,newest_heartbeat,dark_minutes
S1,Entrepot Nord,GW-1,2026-12-12 21:45:33,10
S2,Bureaux Sud,GW-2,2026-12-12 21:45:33,3
zone,site,label,oldest_heartbeat,heartbeat_minutes
Z-11,S1,Quai Nord,2026-12-12 21:45:33,3
Z-21,S2,Plateau bureaux,2026-12-12 21:45:33,3
Z-22,S2,Salle serveurs,2026-12-12 21:45:33,3
```

Three minutes later, every zone's oldest heartbeat is past its period, and S2 is dark:

```console
$ lm inbox
ID  WHEN  PROCESS         MESSAGE                                                                                        ENTITY_KEY
6   1min  fire-zone-held  Zone Z-11 (Quai Nord, site S1): coverage not attested — oldest heartbeat 2026-12-12T21:45:33Z  Z-11
5   1min  fire-site-dark  Site S2 (Bureaux Sud): no detector heard since 2026-12-12T21:45:33Z — gateway GW-2 to check    S2
```

S2 decides; Z-21 and Z-22, its zones, stay silent; Z-11, whose site is heard, decides. At 21:50:07
the gateway is back: S2 is heard, and Z-22's detectors are; Z-21's oldest one still is not:

```console
$ lm inbox
ID  WHEN      PROCESS         MESSAGE                                                                                              ENTITY_KEY
13  just now  fire-zone-held  Zone Z-21 (Plateau bureaux, site S2): coverage not attested — oldest heartbeat 2026-12-12T21:45:33Z  Z-21
6   2min      fire-zone-held  Zone Z-11 (Quai Nord, site S1): coverage not attested — oldest heartbeat 2026-12-12T21:45:33Z        Z-11
5   2min      fire-site-dark  Site S2 (Bureaux Sud): no detector heard since 2026-12-12T21:45:33Z — gateway GW-2 to check          S2
```

- **A zone is held while its site (`key: site`) is dark.** A site and its zones that go silent at
  the same minute: the site decides, the zones do not.
- **Held, a child does not move.** It stays where it was, and decides at its next evaluation once the
  parent has left its condition: a change of its row, or the clock's next pass. Z-21 above, its row
  unchanged, decided at the pass after the site was heard.
- **A child decided before its parent** keeps its decision: nothing is withdrawn.
- **Nothing holds**, and the child decides, when:
    - the parent is disabled or removed;
    - the parent is applied again under another scope, on a metric, or on an Entity matched otherwise;
    - the child row has no `key` value;
    - the parent has no row for it;
    - the parent's verdict is unknown;
    - the parent cannot be judged: its view is gone, or its key is of another type.
- **A parent with bands** holds while its row is in any band; one holding for a duration
  (`spec.hold`) holds from the moment its condition is true.
- **Refused at apply:**
    - a parent that is not applied in the same scope. One of another scope is refused as one that
      does not exist;
    - a parent on a metric or on a table: its row is found by an Entity's match key, of one column;
    - a `key` that is not a column of `on.table`;
    - a chain of parents leading back to the Process: Processes holding one another would all stay
      silent.

```console
$ lm process apply -f docs/apps/demo/processes/94-refused-held-by-unknown.yaml
Error: API error 400: spec.held_by.process: no Process fire-panel-down in the 'fire' scope — apply the parent first
```

## See also

- [Processes — time](processes-time.md) — the silence each detector is judged on
