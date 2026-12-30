# Cheat sheet

The minimum that operates lumnik, on one page. Unknown word: [glossary](glossary.md).

## Stand it up

```bash
./deploy/selfhost/up.sh           # first run writes .env with fresh secrets — BACK IT UP
./deploy/selfhost/health.sh       # UP, or DOWN with the failing check named
./deploy/selfhost/logs.sh hub     # follow the hub (see: Reading the logs)
```

- On an ARM machine, with the Pro image: `up.sh --build`. That image is `linux/amd64` only; the Open one runs on both.

Full walkthroughs: [Deploy](deploy.md) · [Reading the logs](recipes/logs.md).

## The ten commands

| # | Command | What it does |
|---|---|---|
| 1 | `lm login` | authenticate once; `lm` remembers the context |
| 2 | `lm validate -f FILE` | dry-run a **`kind: Connector`** manifest: errors field by field. The other kinds have no dry-run: their apply checks first, and refuses rather than half-writes |
| 3 | `lm apply -f FILE` | apply a connector manifest (upsert) |
| 4 | `lm connector run NAME` | run it now |
| 5 | `lm run list --connector NAME` | the run ledger — records in/out/skip at a glance |
| 6 | `lm dlq list --run ID` | exactly which rows fell out, and why |
| 7 | `lm entity apply -f FILE` | fuse sources into one canonical entity. A connector that feeds an entity cannot be deleted: `lm entity delete NAME` first |
| 8 | `lm workflow apply -f FILE` | declare a lifecycle. It lists the status values your data holds and the manifest does not declare |
| 9 | `lm ask --scope S "question"` | ask the data. It prints the answer, the rows *and the SQL that ran*; `-o json` gives the whole result. **lumnik Pro** |
| 10 | `lm secret set NAME` | store a secret. It prompts, and shows nothing. `lm secret set NAME -` reads stdin, for a multi-line key or a script. No command prints a value back. `lm secret scope NAME SCOPES` lets the connectors carrying all those scopes read it |

The full surface (sources, endpoints, mappings, tags, observations…) is in the
[CLI & TUI reference](cli/lm-reference.md).

Command 5 is the screen you will read most. On every row, `IN = OUT + SKIPPED`:

```
$ lm run list
ID        CONNECTOR     ENDPOINT  STATUS     IN  OUT  SKIPPED  DEAD-LETTERS  STARTED           ENDED             COVERAGE
2097ed7b  customers     default   Completed  12  12   0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
de40fc07  orders        default   Completed  10  8    2        2             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
6042a509  products      default   Failed     0   0    0        0             2026-12-28 16:14  2026-12-28 16:14
a5e8a0f6  crm-contacts  default   Completed  5   5    0        0             2026-12-28 16:14  2026-12-28 16:14  2026-12-28 16:14
```

- **`Failed`** is the run itself (source unreachable, bad credentials): `lm run get 6042a509` prints the reason.
- **`DEAD-LETTERS`** are rows set aside with their reason: `lm dlq list`.
- **Stop a running run:** `lm run cancel ID`. It ends at once, or after the batch it is writing.
- Every `-f` also takes `-f -` (stdin), and every listing takes `-o json`:
  [Integration as code](integration-as-code.md).
- On the open edition, command 9 answers `Error: this hub's build has no Ask: …`. See
  [which edition you installed](editions.md#which-edition-am-i-running).

## The TUI in six keys

`lm` with no arguments opens the TUI:

| Key | Does |
|---|---|
| `:` | command palette — `:sources` `:runs` `:dlq` `:ask` `:inbox` `:outputs` … |
| `r` | refresh |
| `d` | describe the selected row |
| `y` | yank the row to the clipboard |
| `?` | help |
| `q` | quit |

`:runs`, `:dlq` and `:inbox` live-update — you can watch a run while it happens.

## The five addresses

| What | Where |
|---|---|
| Hub API | `http://localhost:8080` — health: `./deploy/selfhost/health.sh` ([observability](operations/observability.md)) |
| Try the API | the spec, saved from inside the hub's container: [Postman recipe](recipes/test-the-api.md) |
| Keycloak | `http://localhost:8180/realms/lumnik` |
| The PWA | `http://localhost:8080/app/` |
| This documentation | [docs.lumnik.io](https://docs.lumnik.io/) |

## The three files

| File | Why it matters |
|---|---|
| `.env` | every secret of the stack. Losing `LUMNIK_SECRET_MASTER_KEY` makes stored secrets unrecoverable: [back it up](operations/backup-restore.md) |
| `docker-compose.selfhost.yml` | the stack definition `up.sh` drives |
| `~/.lm/config.yaml` | `lm`'s contexts (server, token, TLS trust) |

## When it refuses

| You see | It means | Where to look |
|---|---|---|
| `Error: access refused (403): scope not granted` | your user holds scope roles, and this resource is in none of them | [Scopes](rag/scopes.md) |
| `Je ne peux pas répondre à partir des données disponibles…` from `lm ask` | a [guard](transparency/ask-honesty.md) refused rather than guess. The message says what to do next | [When Ask refuses](transparency/ask-honesty.md) |
| `… is not read the same by every YAML reader lumnik uses`, about a value, an alias `*name` or a merge key `<<` | the YAML is written in a way two readers understand differently | Quote the value (`"010"`), or write it plainly: `31`, `0.5`, `true`, `null`. Write aliases and merged keys out in full. [These forms](operations/upgrade.md#an-unquoted-value-the-readers-read-apart-is-refused) |
| `this value does not fit its tag`, `this key is already written above in the same mapping`, `a key that is a list or a mapping cannot be sent` | `lm` cannot send this YAML to the hub as it is written | Drop the tag `!!`, or write a value of its type. Of a key written twice, keep one. Write a key as text. [What `lm` refuses](operations/upgrade.md#lm-sends-a-date-as-written) |
| `… is already written by connector '…'` | one connector writes a table | give this one its own table with `target:`, or delete the other |
| `secret … does not serve scope …` | a connector reads a secret only when it carries all its scopes | `lm secret scope NAME SCOPES` |
| a run with `SKIPPED > 0` | rows counted and not written: filtered out on purpose, already present, or set aside. `DEAD-LETTERS` is the part set aside, with its reason | [Ingestion honesty](transparency/ingestion-honesty.md) |
